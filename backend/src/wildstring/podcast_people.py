"""Podcast identities and same-show voice matching. Voiceprints stay on the server."""

import hashlib
import json
from collections import defaultdict
from math import sumprod
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import Depends, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field

from wildstring.library.repository import now
from wildstring.podcast_access import (
    catalog_manager,
    personal_ids,
    require_episode,
    require_programme,
)
from wildstring.podcast_transcription import (
    _to_unit_vector,
    player_speaker,
    segment_cluster_id,
)


def reset_episode(db, episode_id):
    """Called in the same transaction as a full replacement of the transcript."""
    db.execute("DELETE FROM podcast_episode_people WHERE episode_id=?", (episode_id,))
    db.execute("DELETE FROM podcast_speaker_rejections WHERE episode_id=?", (episode_id,))


# Suggestions are reviewed manually. Only a new full transcript may use the higher gate.
MIN_SPEECH_SECONDS = 3
MIN_SIMILARITY = 0.65
AUTO_SIMILARITY = 0.80
MIN_MARGIN = 0.05

Identifier = Annotated[str, Field(min_length=1, max_length=256)]
Name = Annotated[str, Field(min_length=1, max_length=80)]


class Input(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True, strict=True)


class Target(Input):
    speaker_id: Identifier


class Rename(Target):
    action: Literal["rename"]
    name: Name


class Create(Target):
    action: Literal["create"]
    name: Name
    remember: bool = False


class Bind(Target):
    action: Literal["bind"]
    person_id: Identifier
    remember: bool = False


class Reject(Target):
    action: Literal["reject"]
    person_id: Identifier


class Split(Target):
    action: Literal["split"]
    segment_indices: list[Annotated[int, Field(ge=0)]] = Field(min_length=1)
    name: Name


class Merge(Target):
    action: Literal["merge"]
    target_speaker_id: Identifier


Change = Annotated[Rename | Create | Bind | Reject | Split | Merge, Field(discriminator="action")]


class Edits(Input):
    transcript_version: int = Field(ge=1)
    changes: list[Change] = Field(min_length=1, max_length=100)
    cross_podcast: bool = False


class Scope(Input):
    episode_id: Identifier
    cross_podcast: bool = False


class Hit(Target):
    episode_id: Identifier
    transcript_version: int = Field(ge=1)


class Apply(Scope):
    preview_digest: str = Field(pattern="^[0-9a-f]{64}$")
    matches: list[Hit] = Field(min_length=1)


def _manager(db, user):
    if not catalog_manager(db, user["id"]):
        raise HTTPException(403, "transcription_forbidden")


def _person(db, person_id):
    row = db.execute("SELECT name FROM podcast_people WHERE id=?", (person_id,)).fetchone()
    if row is None:
        raise HTTPException(404, "podcast_person_not_found")
    return row["name"]


def _identities(db, podcast_id, *, samples_only=False):
    """Only associations whose current alias still agrees with the identity."""
    rows = db.execute(
        """SELECT a.*,e.podcast_id,e.title,t.speaker_map_json,t.review_scope
           FROM podcast_episode_people a JOIN podcast_episodes e ON e.id=a.episode_id
           JOIN podcast_episode_transcripts t ON t.episode_id=e.id
           WHERE a.person_id IS NOT NULL AND (? IS NULL OR e.podcast_id=?)
           AND (NOT ? OR a.sample_json IS NOT NULL)
           ORDER BY a.name,a.person_id,a.episode_id,a.speaker_id""",
        (podcast_id, podcast_id, samples_only),
    )
    for row in rows:
        if json.loads(row["speaker_map_json"]).get(row["speaker_id"]) != row["name"]:
            continue
        yield row


def _registry(db, podcast_id, *, samples_only=False):
    people = {}
    samples = defaultdict(list)
    for row in _identities(db, podcast_id, samples_only=samples_only):
        person_id = row["person_id"]
        people[person_id] = row["name"]
        if row["sample_json"]:
            vector = json.loads(row["sample_json"])
            samples[row["sample_model"], len(vector)].append(
                (person_id, vector, row["episode_id"], row["podcast_id"], row["title"])
            )
    return people, samples


def _suggest(voice, registry, denied):
    people, samples = registry
    if not voice:
        return [], "missing_voice"
    model, vector = voice
    if not samples:
        return [], "no_samples"
    pool = samples.get((model, len(vector)))
    if not pool:
        return [], "incompatible_model"
    best = {}
    for person_id, sample, episode_id, podcast_id, title in pool:
        if person_id in denied:
            continue
        score = sumprod(vector, sample)
        if person_id not in best or score > best[person_id]["score"]:
            best[person_id] = {
                "person_id": person_id,
                "name": people[person_id],
                "score": round(score, 5),
                "source": "confirmed_sample",
                "episode_title": title,
                "episode_id": episode_id,
                "podcast_id": podcast_id,
            }
    ranked = sorted(best.values(), key=lambda x: -x["score"])[:2]
    if not ranked:
        return [], "rejected"
    if ranked[0]["score"] < MIN_SIMILARITY:
        return [], "low_similarity"
    if len(ranked) == 2 and round(ranked[0]["score"] - ranked[1]["score"], 5) < MIN_MARGIN:
        return ranked, "ambiguous"
    return ranked, "confirm"


class Transcript:
    """A single ready transcript, retaining raw text and per-line overrides on every write."""

    def __init__(self, db, episode_id, version=None):
        row = db.execute(
            """SELECT transcript_version, review_scope, speaker_map_json, embedding_model,
                      embedding_dim, cluster_embeddings_json,
                      COALESCE(polished_segments_json, raw_segments_json) AS segments
               FROM podcast_episode_transcripts WHERE episode_id=? AND status='ready'""",
            (episode_id,),
        ).fetchone()
        if not row:
            raise HTTPException(404, "podcast_transcript_not_found")
        self.id = episode_id
        self.version = row["transcript_version"]
        if version is not None and self.version != version:
            raise HTTPException(409, "podcast_transcript_conflict")
        self.reviewed = row["review_scope"] != "none"
        self.aliases = json.loads(row["speaker_map_json"])
        self.segments = json.loads(row["segments"])
        self.model = row["embedding_model"]
        self.dim = row["embedding_dim"]
        self.vectors = json.loads(row["cluster_embeddings_json"])
        self.regrouped = False
        self.groups = defaultdict(list)
        for index, segment in enumerate(self.segments):
            self.groups[segment_cluster_id(segment)].append(index)
        self.bindings = {
            a["speaker_id"]: a
            for a in db.execute(
                "SELECT * FROM podcast_episode_people WHERE episode_id=?", (self.id,)
            )
        }
        self.denied = defaultdict(set)
        for rejection in db.execute(
            "SELECT * FROM podcast_speaker_rejections WHERE episode_id=?", (self.id,)
        ):
            self.denied[rejection["speaker_id"]].add(rejection["person_id"])

    def voice(self, speaker_id):
        entry = self.vectors.get(speaker_id)
        if not isinstance(entry, dict) or not self.model:
            return None
        if entry.get("embedding_model", self.model) != self.model:
            return None
        vector = _to_unit_vector(entry.get("embedding"))
        if vector and len(vector) == self.dim:
            return self.model, vector
        return None

    def describe(self, speaker_id, registry):
        lines = [self.segments[i] for i in self.groups[speaker_id]]
        duration = sum(s["end"] - s["start"] for s in lines)
        clip = max(lines, key=lambda s: s["end"] - s["start"])
        name = self.aliases.get(speaker_id, lines[0]["speaker"])
        binding = self.bindings.get(speaker_id)
        if binding and binding["name"] != name:
            binding = None
        voice = self.voice(speaker_id)
        effective = duration
        if voice:
            measured = self.vectors[speaker_id].get("duration")
            if isinstance(measured, (int, float)):
                effective = min(duration, measured)
        candidates = []
        if any(line.get("speaker_override") for line in lines):
            reason = "line_override"
        elif effective < MIN_SPEECH_SECONDS:
            reason = "short_speech"
        elif binding or self.reviewed:
            reason = "confirmed" if binding else "reviewed"
        else:
            candidates, reason = _suggest(voice, registry, self.denied[speaker_id])
        return {
            "speaker_id": speaker_id,
            "name": name,
            "duration": round(duration, 3),
            "clip": {"start": clip["start"], "end": min(clip["start"] + 12, clip["end"])},
            "person_id": binding["person_id"] if binding else None,
            "auto_score": binding["auto_score"] if binding and not self.reviewed else None,
            "remembered": bool(binding and binding["sample_json"]),
            "can_remember": bool(voice and reason not in {"short_speech", "line_override"}),
            "has_voice": bool(voice),
            "reason": reason,
            "candidates": candidates,
        }

    def assign(
        self,
        db,
        speaker_id,
        name,
        person_id=None,
        *,
        remember=False,
        batch_id=None,
        auto_score=None,
    ):
        model, sample = None, None
        if remember:
            if not self.describe(speaker_id, ({}, {}))["can_remember"]:
                raise HTTPException(422, "podcast_voice_unavailable")
            model, vector = self.voice(speaker_id)
            sample = json.dumps(vector)
        db.execute(
            """INSERT OR REPLACE INTO podcast_episode_people
               (episode_id,speaker_id,name,person_id,sample_model,sample_json,batch_id,previous_name,auto_score)
               VALUES (?,?,?,?,?,?,?,?,?)""",
            (
                self.id,
                speaker_id,
                name,
                person_id,
                model,
                sample,
                batch_id,
                self.aliases.get(speaker_id) if batch_id or auto_score is not None else None,
                auto_score,
            ),
        )
        self.aliases[speaker_id] = name
        if person_id:
            db.execute(
                """DELETE FROM podcast_speaker_rejections
                   WHERE episode_id=? AND speaker_id=? AND person_id=?""",
                (self.id, speaker_id, person_id),
            )

    def change(self, db, item):
        speaker = item.speaker_id
        if speaker not in self.groups:
            raise HTTPException(422, "unknown_podcast_speaker")
        if isinstance(item, Rename):
            self.assign(db, speaker, item.name)
        elif isinstance(item, Create):
            person_id = uuid4().hex
            db.execute("INSERT INTO podcast_people(id,name) VALUES (?,?)", (person_id, item.name))
            self.assign(db, speaker, item.name, person_id, remember=item.remember)
        elif isinstance(item, Bind):
            self.assign(
                db, speaker, _person(db, item.person_id), item.person_id, remember=item.remember
            )
        elif isinstance(item, Reject):
            _person(db, item.person_id)
            binding = self.bindings.get(speaker)
            if (
                binding
                and binding["auto_score"] is not None
                and binding["person_id"] == item.person_id
            ):
                if self.reviewed or self.aliases.get(speaker) != binding["name"]:
                    raise HTTPException(409, "podcast_transcript_conflict")
                self.aliases[speaker] = binding["previous_name"]
                db.execute(
                    "DELETE FROM podcast_episode_people WHERE episode_id=? AND speaker_id=?",
                    (self.id, speaker),
                )
            db.execute(
                "INSERT OR IGNORE INTO podcast_speaker_rejections VALUES (?,?,?)",
                (self.id, speaker, item.person_id),
            )
        else:
            # The old centroid no longer represents either group. Preserve overrides and text.
            if isinstance(item, Split):
                indices = set(item.segment_indices)
                if not indices < set(self.groups[speaker]):
                    raise HTTPException(422, "invalid_podcast_speaker_split")
                target = uuid4().hex
                self.assign(db, target, item.name)
            else:
                target = item.target_speaker_id
                if target == speaker or target not in self.groups:
                    raise HTTPException(422, "invalid_podcast_speaker_merge")
                indices = set(self.groups[speaker])
                del self.groups[speaker]
                self.aliases.pop(speaker, None)
                db.execute(
                    "DELETE FROM podcast_episode_people WHERE episode_id=? AND speaker_id=?",
                    (self.id, speaker),
                )
                db.execute(
                    "DELETE FROM podcast_speaker_rejections WHERE episode_id=? AND speaker_id=?",
                    (self.id, speaker),
                )
            for index in indices:
                self.segments[index]["cluster_id"] = target
            for cid in (speaker, target):
                self.vectors.pop(cid, None)
            db.execute(
                """UPDATE podcast_episode_people SET sample_json=NULL,sample_model=NULL,
                   batch_id=NULL,previous_name=NULL,auto_score=NULL WHERE episode_id=? AND speaker_id IN (?,?)""",
                (self.id, speaker, target),
            )
            self.regrouped = True

    def save(self, db, *, advance_version=True):
        count = len({player_speaker(line, self.aliases) for line in self.segments})
        db.execute(
            """UPDATE podcast_episode_transcripts SET transcript_version=transcript_version+?,
               speaker_map_json=?,speaker_count=?,updated_at=? WHERE episode_id=?""",
            (
                int(advance_version),
                json.dumps(self.aliases, ensure_ascii=False),
                count,
                now(),
                self.id,
            ),
        )
        if self.regrouped:
            db.execute(
                """UPDATE podcast_episode_transcripts SET polished_segments_json=?,
                   cluster_embeddings_json=? WHERE episode_id=?""",
                (json.dumps(self.segments, ensure_ascii=False), json.dumps(self.vectors), self.id),
            )
        return count


def recognize_new_transcript(db, episode_id):
    """Run only inside full completion, after removing the previous episode's samples."""
    show = db.execute(
        "SELECT podcast_id FROM podcast_episodes WHERE id=?", (episode_id,)
    ).fetchone()[0]
    registry = _registry(db, show, samples_only=True)
    if not registry[1]:
        return None
    transcript = Transcript(db, episode_id)
    changed = False
    for speaker in transcript.groups:
        item = transcript.describe(speaker, registry)
        if item["reason"] != "confirm":
            continue
        best = item["candidates"][0]
        if best["score"] >= AUTO_SIMILARITY:
            transcript.assign(
                db, speaker, best["name"], best["person_id"], auto_score=best["score"]
            )
            changed = True
    if changed:
        # The INSERT / replacement already advanced the transcript version.
        return transcript.save(db, advance_version=False)
    return None


def _show_people(db, podcast_id):
    people = {}
    appearances = defaultdict(set)
    automatic = []
    for row in _identities(db, podcast_id):
        person = row["person_id"]
        point = {
            "episode_id": row["episode_id"],
            "episode_title": row["title"],
            "speaker_id": row["speaker_id"],
            "name": row["name"],
        }
        appearances[person].add(row["episode_id"])
        entry = people.setdefault(person, {**point, "person_id": person, "samples": 0})
        if row["sample_json"]:
            entry.update(point)
            entry["samples"] += 1
        if row["auto_score"] is not None and row["review_scope"] == "none":
            automatic.append({**point, "score": row["auto_score"]})
    for person, entry in people.items():
        entry["episodes"] = len(appearances[person])
    return {
        "people": sorted(people.values(), key=lambda x: -x["episodes"]),
        "automatic": automatic,
    }


def _discover(db, podcast_id):
    """On-demand, read-only. Compare to fixed exemplars, never friends of friends."""
    registry = _registry(db, podcast_id, samples_only=True)
    pending = []
    anchors = defaultdict(list)
    rows = db.execute(
        """SELECT e.id,e.title FROM podcast_episode_transcripts t
           JOIN podcast_episodes e ON e.id=t.episode_id
           WHERE e.podcast_id=? AND t.status='ready' AND t.review_scope='none'
           AND t.embedding_model IS NOT NULL AND t.cluster_embeddings_json!='{}'
           ORDER BY e.pub_date DESC,e.id""",
        (podcast_id,),
    )
    for row in rows:
        transcript = Transcript(db, row["id"])
        # The worker may produce many local clusters per voice over a long episode.
        # Use the longest eligible example per local label for discovery only.
        unknown = {}
        for speaker in transcript.groups:
            if speaker in transcript.bindings:
                continue
            item = transcript.describe(speaker, registry)
            point = {
                "episode_id": row["id"],
                "episode_title": row["title"],
                "speaker_id": speaker,
                "name": item["name"],
                "clip": item["clip"],
            }
            if item["candidates"]:
                best = item["candidates"][0]
                pending.append(
                    {
                        **point,
                        "candidate": best["name"],
                        "score": best["score"],
                        "ambiguous": item["reason"] == "ambiguous",
                    }
                )
            elif item["reason"] in {"low_similarity", "no_samples", "incompatible_model"}:
                prev = unknown.get(item["name"])
                if not prev or item["duration"] > prev[0]:
                    unknown[item["name"]] = (item["duration"], point)

        pool = anchors[transcript.model, transcript.dim]
        for _, point in unknown.values():
            _, vector = transcript.voice(point["speaker_id"])
            best = max(pool, key=lambda a: sumprod(vector, a[0]), default=None)
            if best and sumprod(vector, best[0]) >= AUTO_SIMILARITY:
                best[1].add(row["id"])
                continue
            # Bound comparison work on guest-heavy shows. Keep recurrent voices first.
            if len(pool) >= 64:
                pool.remove(min(pool, key=lambda a: len(a[1])))
            pool.append((vector, {row["id"]}, point))
    recurring = [
        {**point, "episodes": len(episodes)}
        for pool in anchors.values()
        for _, episodes, point in pool
        if len(episodes) >= 3
    ]
    return {
        "pending": pending,
        "recurring": sorted(recurring, key=lambda x: -x["episodes"]),
    }


def _speakers(db, episode_id, scope):
    transcript = Transcript(db, episode_id)
    registry = _registry(db, scope)
    return {
        "transcript_version": transcript.version,
        "speakers": [
            transcript.describe(cid, registry)
            | {
                "segments": [
                    {
                        "index": i,
                        "start": transcript.segments[i]["start"],
                        "end": transcript.segments[i]["end"],
                        "text": transcript.segments[i]["text"][:100],
                        "override": transcript.segments[i].get("speaker_override"),
                    }
                    for i in indices
                ]
            }
            for cid, indices in transcript.groups.items()
        ],
        "people": [{"id": key, "name": value} for key, value in registry[0].items()],
    }


def _preview(db, user, person_id, body):
    podcast_id = require_episode(db, user["id"], body.episode_id)
    _manager(db, user)
    _person(db, person_id)
    scope = None if body.cross_podcast else podcast_id
    registry = _registry(db, scope)
    compatible = {
        key for key, pool in registry[1].items() if any(sample[0] == person_id for sample in pool)
    }
    rows = db.execute(
        """SELECT e.id,e.title,e.podcast_id,p.title AS podcast_title,t.embedding_model,t.embedding_dim
           FROM podcast_episodes e JOIN podcasts p ON p.id=e.podcast_id
           JOIN podcast_episode_transcripts t ON t.episode_id=e.id
           WHERE (? IS NULL OR e.podcast_id=?) AND e.id!=? AND t.status='ready'
           AND t.review_scope='none' ORDER BY e.pub_date DESC,e.id""",
        (scope, scope, body.episode_id),
    )
    matches = []
    for row in rows:
        if (row["embedding_model"], row["embedding_dim"]) not in compatible:
            continue
        transcript = Transcript(db, row["id"])
        for speaker in transcript.groups:
            if speaker in transcript.bindings:
                continue
            item = transcript.describe(speaker, registry)
            if item["reason"] != "confirm":
                continue
            candidate = item["candidates"][0]
            if candidate["person_id"] != person_id:
                continue
            matches.append(
                {
                    "episode_id": row["id"],
                    "episode_title": row["title"],
                    "podcast_id": row["podcast_id"],
                    "podcast_title": row["podcast_title"],
                    "speaker_id": speaker,
                    "transcript_version": transcript.version,
                    "name": item["name"],
                    "clip": item["clip"],
                    "score": candidate["score"],
                    "source_episode_id": candidate["episode_id"],
                }
            )
    basis = [person_id, body.episode_id, body.cross_podcast, matches]
    return {
        "preview_digest": hashlib.sha256(json.dumps(basis).encode()).hexdigest(),
        "matches": matches,
    }


def _profile(db, user, person_id):
    manager = catalog_manager(db, user["id"])
    allowed = None if manager else personal_ids(db, user["id"])
    rows = db.execute(
        """SELECT a.speaker_id,a.name,a.episode_id,p.id AS podcast_id,p.title AS podcast_title,
                  e.title AS episode_title,t.speaker_map_json
           FROM podcast_episode_people a JOIN podcast_episodes e ON a.episode_id=e.id
           JOIN podcasts p ON p.id=e.podcast_id
           JOIN podcast_episode_transcripts t ON t.episode_id=e.id
           WHERE a.person_id=? ORDER BY e.pub_date DESC,e.id""",
        (person_id,),
    )
    appearances = {}
    for row in rows:
        if allowed is not None and row["podcast_id"] not in allowed:
            continue
        if json.loads(row["speaker_map_json"]).get(row["speaker_id"]) != row["name"]:
            continue
        appearances[row["episode_id"]] = {
            key: row[key] for key in ("episode_id", "episode_title", "podcast_id", "podcast_title")
        }
    if not appearances and not manager:
        raise HTTPException(404, "podcast_person_not_found")
    batches = []
    if manager:
        batches = [
            dict(b)
            for b in db.execute(
                """SELECT id,created_at,hit_count FROM podcast_people_batches
               WHERE person_id=? AND reverted_at IS NULL ORDER BY created_at DESC""",
                (person_id,),
            )
        ]
    return {
        "id": person_id,
        "name": _person(db, person_id),
        "appearances": list(appearances.values()),
        "batches": batches,
    }


def routes(router, auth, database):
    session = Annotated[dict, Depends(auth.require_session)]
    client = [Depends(auth.require_client)]

    @router.get("/{podcast_id}/people")
    def show_people(podcast_id: str, user: session, response: Response):
        response.headers["Cache-Control"] = "no-store"
        with database.connect() as db:
            require_programme(db, user["id"], podcast_id)
            _manager(db, user)
            return _show_people(db, podcast_id)

    @router.get("/{podcast_id}/people/discovery")
    def discovery(podcast_id: str, user: session, response: Response):
        response.headers["Cache-Control"] = "no-store"
        with database.connect() as db:
            require_programme(db, user["id"], podcast_id)
            _manager(db, user)
            return _discover(db, podcast_id)

    @router.get("/episodes/{episode_id}/speakers")
    def speakers(episode_id: str, user: session, response: Response, cross_podcast: bool = False):
        response.headers["Cache-Control"] = "no-store"
        with database.connect() as db:
            show = require_episode(db, user["id"], episode_id)
            _manager(db, user)
            return _speakers(db, episode_id, None if cross_podcast else show)

    @router.patch("/episodes/{episode_id}/speakers", dependencies=client)
    def edit(episode_id: str, user: session, body: Edits):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            show = require_episode(db, user["id"], episode_id)
            _manager(db, user)
            transcript = Transcript(db, episode_id, body.transcript_version)
            touched = set()
            for item in body.changes:
                targets = {item.speaker_id}
                if isinstance(item, Merge):
                    targets.add(item.target_speaker_id)
                if targets & touched:
                    raise HTTPException(422, "duplicate_podcast_speaker")
                touched.update(targets)
                transcript.change(db, item)
            transcript.save(db)
            return _speakers(db, episode_id, None if body.cross_podcast else show)

    @router.get("/people/{person_id}")
    def profile(person_id: str, user: session, response: Response):
        response.headers["Cache-Control"] = "no-store"
        with database.connect() as db:
            return _profile(db, user, person_id)

    @router.post("/people/{person_id}/matches/preview", dependencies=client)
    def preview(person_id: str, user: session, body: Scope):
        with database.connect() as db:
            return _preview(db, user, person_id, body)

    @router.post("/people/{person_id}/matches/apply", dependencies=client)
    def apply(person_id: str, user: session, body: Apply):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            preview = _preview(db, user, person_id, body)
            valid = {
                (m["episode_id"], m["speaker_id"], m["transcript_version"])
                for m in preview["matches"]
            }
            if body.preview_digest != preview["preview_digest"]:
                raise HTTPException(409, "podcast_transcript_conflict")
            selected = defaultdict(list)
            for hit in body.matches:
                key = hit.episode_id, hit.speaker_id, hit.transcript_version
                if key not in valid:
                    raise HTTPException(409, "podcast_transcript_conflict")
                valid.remove(key)
                selected[hit.episode_id].append(hit.speaker_id)
            batch = uuid4().hex
            name = _person(db, person_id)
            db.execute(
                """INSERT INTO podcast_people_batches(id,person_id,created_at,hit_count)
                   VALUES (?,?,?,?)""",
                (batch, person_id, now(), len(body.matches)),
            )
            for episode, speakers in selected.items():
                transcript = Transcript(db, episode)
                for speaker in speakers:
                    transcript.assign(db, speaker, name, person_id, batch_id=batch)
                transcript.save(db)
            return {"batch_id": batch, "applied": len(body.matches), "episode_ids": list(selected)}

    @router.post("/people/{person_id}/matches/{batch_id}/undo", dependencies=client)
    def undo(person_id: str, batch_id: str, user: session):
        with database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            _manager(db, user)
            batch = db.execute(
                """SELECT hit_count FROM podcast_people_batches
                   WHERE id=? AND person_id=? AND reverted_at IS NULL""",
                (batch_id, person_id),
            ).fetchone()
            if not batch:
                raise HTTPException(409, "podcast_transcript_conflict")
            hits = defaultdict(list)
            for hit in db.execute(
                "SELECT * FROM podcast_episode_people WHERE batch_id=?", (batch_id,)
            ):
                hits[hit["episode_id"]].append(hit)
            restored = 0
            changed = []
            for episode, items in hits.items():
                transcript = Transcript(db, episode)
                edited = False
                for item in items:
                    speaker = item["speaker_id"]
                    if transcript.aliases.get(speaker) != item["name"]:
                        continue
                    if item["previous_name"] is None:
                        transcript.aliases.pop(speaker)
                    else:
                        transcript.aliases[speaker] = item["previous_name"]
                    restored += 1
                    edited = True
                if edited:
                    transcript.save(db)
                    changed.append(episode)
            db.execute("DELETE FROM podcast_episode_people WHERE batch_id=?", (batch_id,))
            db.execute(
                "UPDATE podcast_people_batches SET reverted_at=? WHERE id=?", (now(), batch_id)
            )
            return {
                "restored": restored,
                "skipped": batch["hit_count"] - restored,
                "episode_ids": changed,
            }

"""Real pagination, same-day ties, scopes, and full-text search in a large show."""

from fastapi.testclient import TestClient

from wildstring.database import Database

HEADERS = {"X-Wildstring-Client": "web"}
BASE = "/api/v1/podcasts"
PAGE = f"{BASE}/large/episodes"


def test_large_show_catalog(settings, authenticated_client):
    with authenticated_client(settings) as client:
        db = Database(settings.data_dir)
        description = "长简介" * 1000
        with db.connect(write=True) as conn:
            conn.execute("""INSERT INTO podcasts(id,title,feed_url,created_at)
                VALUES ('large','大节目','https://example.invalid/large','2026-10-01')""")
            conn.executemany(
                """INSERT INTO podcast_episodes(
                    id,podcast_id,guid,title,description,audio_url,created_at,
                    pub_date,duration_seconds,download_status)
                    VALUES (?,'large',?,?,?,'https://example.invalid/e.mp3','2026-10-01',?,?,?)""",
                [
                    (
                        f"ep-{i:03}",
                        str(i),
                        f"第 {i} 期" if i >= 3 else "无期数",
                        description + ("Straße%_命中" if i == 16 else ""),
                        "Mon, 25 Aug 2025 12:00:00 GMT" if i >= 3 else "",
                        700 - i,
                        "downloaded" if i in (617, 618) else "none",
                    )
                    for i in range(619)
                ],
            )
        for identity, position in [("ep-618", 82), ("ep-016", 10)]:
            assert client.put(
                f"{BASE}/episodes/{identity}/progress",
                headers=HEADERS,
                json={
                    "session_id": f"catalog-session-{identity}",
                    "device_id": "browser-podcast",
                    "base_version": 0,
                    "sequence": 1,
                    "position_seconds": position,
                    "duration_seconds": 700 - int(identity[3:]),
                    "event": "ended" if position == 82 else "play",
                },
            ).is_success
        assert client.put(
            f"{BASE}/episodes/ep-016/favorite", headers=HEADERS, json={"favorite": True}
        ).is_success

        with db.connect(write=True) as conn:
            conn.execute("""INSERT INTO podcast_resource_refs(user_id,episode_id,manual,automatic,created_at)
                VALUES ('admin','ep-015',1,1,1),('admin','ep-016',0,1,1)""")
            conn.execute("""INSERT INTO podcast_playback_cache(user_id,episode_id)
                VALUES ('admin','ep-015'),('admin','ep-017')""")

        response = client.get(PAGE, params={"scope": "downloaded"})
        page = response.json()
        assert len(response.content) < 8000
        assert page["total"] == 2 and page["next_cursor"] is None
        assert page["saved_episodes"] == 3
        assert page["podcast"]["total_episodes"] == 619
        assert page["podcast"]["unplayed_episodes"] == 618
        assert page["podcast"]["downloaded_episodes"] == 2
        assert page["resume_episode"]["id"] == "ep-016"
        assert page["resume_episode"]["position_seconds"] == 10
        assert [episode["id"] for episode in page["episodes"]] == ["ep-618", "ep-617"]
        assert all(episode["description_truncated"] for episode in page["episodes"])
        assert client.get(PAGE, params={"scope": "saved"}).json()["total"] == 3
        assert (
            client.get(PAGE, params={"scope": "downloaded", "filter": "unplayed"}).json()["total"]
            == 1
        )
        match = client.get(
            PAGE, params={"scope": "saved", "filter": "favorited", "q": " STRASSE%_命中 "}
        ).json()
        assert match["total"] == 1
        assert match["episodes"][0]["id"] == "ep-016"
        assert "命中" not in match["episodes"][0]["description"]
        assert match["episodes"][0]["resource_automatic"] and match["episodes"][0]["favorite"]
        assert client.get(PAGE, params={"q": "第 3 期"}).json()["total"] == 1
        assert client.get(PAGE, params={"q": "无结果"}).json()["total"] == 0
        assert (
            client.get(PAGE, params={"sort": "duration", "order": "asc"}).json()["episodes"][0][
                "id"
            ]
            == "ep-618"
        )
        assert (
            client.get(
                PAGE, params={"sort": "episode_number", "order": "asc", "after": "ep-000"}
            ).json()["episodes"][0]["id"]
            == "ep-003"
        )
        assert client.get(PAGE, params={"sort": "title", "limit": 1}).json()["total"] == 619
        page = client.get(PAGE).json()
        assert len(page["episodes"]) == 25
        seen = [e["id"] for e in page["episodes"]]
        while page["next_cursor"]:
            page = client.get(PAGE, params={"after": page["next_cursor"], "limit": 100}).json()
            seen.extend(e["id"] for e in page["episodes"])
        assert seen == [f"ep-{i:03}" for i in reversed(range(619))]
        for params in ({"after": "other-show"}, {"limit": 101}, {"limit": 0}, {"scope": "illegal"}):
            assert client.get(PAGE, params=params).status_code == 422

        order = client.get(f"{BASE}/large/playback").json()["episodes"]
        assert {e["id"] for e in order} == set(seen)
        assert all("description" not in e and "audio_url" not in e for e in order)
        assert [e["id"] for e in order if e["completed"]] == ["ep-618"]
        episode = client.get(f"{BASE}/episodes/ep-016").json()
        assert episode["description"] == description + "Straße%_命中"
        assert episode["podcast_title"] == "大节目"
        full = client.get(f"{BASE}/large").json()
        assert len(full["episodes"]) == 619
        assert full["episodes"][0]["description"] == description

        account = {"username": "new-listener", "password": "new-listener-password"}
        listener_id = client.post(
            "/api/v1/manage/users", headers=HEADERS, json={**account, "library_ids": []}
        ).json()["id"]
        with TestClient(client.app) as listener:
            assert listener.post("/api/v1/auth/login", headers=HEADERS, json=account).is_success
            for url in (
                PAGE,
                f"{BASE}/large/playback",
                f"{BASE}/episodes/ep-016",
                f"{BASE}/large/episode-selection",
            ):
                assert listener.get(url).status_code == 404
            lookup = {"episode_ids": ["ep-016", "ep-018", "unavailable"]}
            assert listener.post(f"{BASE}/queue/resolve", headers=HEADERS, json=lookup).json() == []
            favorite_request = {"action": "favorite", "episode_ids": ["ep-018", "ep-019"]}
            assert (
                listener.post(
                    f"{BASE}/large/episode-actions", headers=HEADERS, json=favorite_request
                ).status_code
                == 404
            )
            with db.connect(write=True) as conn:
                conn.execute("INSERT INTO podcast_user_catalog VALUES (?, 'large')", (listener_id,))
            other = listener.get(PAGE, params={"filter": "favorited"}).json()
            assert other["total"] == other["saved_episodes"] == 0
            assert other["resume_episode"]["id"] == "ep-618"
            assert listener.post(
                f"{BASE}/large/episode-actions", headers=HEADERS, json=favorite_request
            ).is_success
            summaries = listener.post(f"{BASE}/queue/resolve", headers=HEADERS, json=lookup).json()
            assert {item["id"] for item in summaries} == {"ep-016", "ep-018"}
            assert all(
                "description" not in item
                and "audio_url" not in item
                and not item["position_seconds"]
                for item in summaries
            )
            assert [item["id"] for item in summaries if item["favorite"]] == ["ep-018"]
            assert len(listener.get(f"{BASE}/large/episode-selection?filter=favorited").json()) == 2
            assert len(client.get(f"{BASE}/large/episode-selection?filter=favorited").json()) == 1
            assert other["podcast"]["unplayed_episodes"] == 619


def test_episode_selection_and_actions(settings, authenticated_client):
    with authenticated_client(settings) as client:
        db = Database(settings.data_dir)
        with db.connect(write=True) as conn:
            conn.execute("""INSERT INTO podcasts(id,title,feed_url,created_at) VALUES
              ('a','A','https://example.invalid/a','2026-10-01'),('b','B','https://example.invalid/b','2026-10-01')""")
            conn.executemany(
                """INSERT INTO podcast_episodes(id,podcast_id,guid,title,description,audio_url,created_at,duration_seconds)
                VALUES (?,?,?,?,'','https://example.invalid/a.mp3','2026-10-01',110)""",
                [(str(n), "a" if n < 619 else "b", str(n), f"第 {n} 期") for n in range(620)],
            )
            conn.execute("""INSERT INTO podcast_resource_refs(user_id,episode_id,manual,automatic,created_at)
                VALUES ('admin','3',1,1,1),('admin','5',1,0,1)""")
            conn.execute(
                "INSERT INTO podcast_playback_cache(user_id,episode_id) VALUES ('admin','5')"
            )
        url = f"{BASE}/a/episode-selection"

        def apply(action, ids, **options):
            return client.post(
                f"{BASE}/a/episode-actions",
                headers=HEADERS,
                json={"action": action, "episode_ids": ids, **options},
            )

        selection = client.get(url, params={"sort": "episode_number", "order": "asc"}).json()
        ids = [item["id"] for item in selection]
        assert ids == [str(n) for n in range(619)]
        assert apply("favorite", ["3", "619"]).status_code == 404
        assert apply("favorite", []).status_code == 422
        assert not client.get(url, params={"filter": "favorited"}).json()
        assert apply("favorite", ids).is_success
        assert len(client.get(url, params={"filter": "favorited"}).json()) == 619
        assert apply("unfavorite", ["3", "5", "5"]).is_success
        assert len(client.get(url, params={"filter": "favorited"}).json()) == 617
        queued = []
        client.app.state.podcasts.queue_download_episode = lambda key: queued.append(key)
        assert apply("save", ["5", "3", "5"]).is_success
        assert queued == ["5", "3"]
        assert apply("release", ["3", "5"]).is_success
        saved = client.get(url, params={"scope": "saved"}).json()
        assert {item["id"] for item in saved} == {"3", "5"}
        assert not any(item["saved"] for item in saved)
        result = apply("complete", ["2", "4"], versions={"2": 0, "4": 1}).json()
        assert result["conflicts"] == {"4": 0}
        assert len(result["progress"]) == 1 and result["progress"][0]["position_seconds"] == 110
        assert result["progress"][0]["completed"] and result["progress"][0]["version"] == 1
        assert apply("complete", ["2"], versions={"2": 0}).json() == {
            "progress": [],
            "conflicts": {},
        }
        assert apply("uncomplete", ["2"], versions={"2": 0}).json()["conflicts"] == {"2": 1}
        reset = apply("uncomplete", ["2"], versions={"2": 1}).json()["progress"][0]
        assert not reset["completed"] and reset["position_seconds"] == 0 and reset["version"] == 2

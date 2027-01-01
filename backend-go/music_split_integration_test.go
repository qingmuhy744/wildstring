package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io/fs"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type splitTestAPI func(who, path string, input object, status int) object

func newSplitTestAPI(t *testing.T, s *server) splitTestAPI {
	mux := http.NewServeMux()
	s.registerMusicManagement(mux)
	mux.HandleFunc("GET /api/v1/tracks", s.protected(s.tracks))
	mux.HandleFunc("GET /api/v1/albums/{album}/tracks", s.protected(s.tracks))
	return func(who, path string, input object, status int) object {
		t.Helper()
		raw, err := json.Marshal(input)
		if err != nil {
			t.Fatal(err)
		}
		method := "POST"
		if input == nil {
			method = "GET"
		}
		r := httptest.NewRequest(method, "/api/v1/"+path, bytes.NewReader(raw))
		r.Header.Set("X-Wildstring-Client", "web")
		r.AddCookie(&http.Cookie{Name: cookieName, Value: who})
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var result object
		if w.Code != status || json.Unmarshal(w.Body.Bytes(), &result) != nil {
			t.Fatalf("%s %s: got %d want %d %s", who, path, w.Code, status, w.Body.String())
		}
		return result
	}
}

func splitFFmpeg(t *testing.T, args ...string) []byte {
	t.Helper()
	output, err := exec.Command("ffmpeg", append([]string{"-v", "error", "-xerror"}, args...)...).CombinedOutput()
	if err != nil {
		t.Fatal(err, string(output))
	}
	return output
}

func assertSplitFile(t *testing.T, path, format, codec string, segment object, track int, part string) {
	t.Helper()
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		t.Fatal(err)
	}
	audio, err := probeAudioNative(f, info.Size(), format)
	rate := 44100
	if codec == "opus" {
		rate = 48000
	}
	if err != nil || filepath.Ext(path) != "."+format || audio.Codec != codec || audio.SampleRate != rate ||
		format == "flac" && (audio.Channels != 2 || audio.BitDepth != 24) {
		t.Fatalf("%s: unexpected audio %+v, err=%v", path, audio, err)
	}
	if codec == "mp3" && splitStreamValue(t.Context(), f, "bit_rate") != 160000 {
		t.Fatalf("%s: expected the source MP3 bitrate of 160 kb/s", path)
	}
	tags := readMusicAudioTags(f, format, nil)
	if format == "flac" && (tags.first("album") == "" || tags.first("artist") != "合成艺人" || tags.first("genre") != "Jazz" || tags.first("date") != "2012") {
		t.Fatalf("%s: missing inherited tags %v", path, tags.native)
	}
	if format == "wav" {
		data, err := exec.Command("ffprobe", "-v", "error", "-show_entries", "format_tags", "-of", "json", path).Output()
		var probe probeResult
		if err != nil || json.Unmarshal(data, &probe) != nil {
			t.Fatalf("WAV tags: %v %s", err, data)
		}
		tags = readMusicAudioTags(nil, "", probe.Format.Tags)
	}
	if tags.first("title") != segment["title"] || tags.first("subtitle", "tit3") != stringField(segment, "version") ||
		musicTagNumber(tags.first("track", "tracknumber")) != track || tags.first("partnumber") != part {
		t.Fatalf("%s: unexpected tags %v", path, tags)
	}
}

// The fixtures use steady tones. Compare the gain in 50 ms windows to a
// quarter sine, so a linear ramp or an abrupt mute cannot pass as a fade.
func checkSplitFade(t *testing.T, path string, durationMS, fadeInMS, fadeOutMS int) {
	t.Helper()
	pcm := splitFFmpeg(t, "-i", path, "-ac", "1", "-ar", "8000", "-f", "s16le", "-")
	const bytesPerMS = 16
	const window = 50
	if math.Abs(float64(len(pcm))/bytesPerMS-float64(durationMS)) > window {
		t.Fatalf("%s: decoded %d ms, want %d", path, len(pcm)/bytesPerMS, durationMS)
	}
	rms := func(start int) float64 {
		var sum float64
		for i := start; i < start+window*bytesPerMS; i += 2 {
			sample := float64(int16(binary.LittleEndian.Uint16(pcm[i:])))
			sum += sample * sample
		}
		return math.Sqrt(sum / (window * bytesPerMS / 2))
	}
	level := rms(durationMS / 2 * bytesPerMS)
	if level < 100 {
		t.Fatalf("%s: silent reference window", path)
	}
	for edge, fadeMS := range []int{fadeInMS, fadeOutMS} {
		for offset := 0; offset < fadeMS; offset += window {
			start := offset * bytesPerMS
			if edge == 1 {
				start = min(len(pcm), durationMS*bytesPerMS) - (offset+window)*bytesPerMS
			}
			want := math.Sin(math.Pi / 2 * float64(offset+window/2) / float64(fadeMS))
			if got := rms(start) / level; math.Abs(got-want) > 0.05 {
				t.Fatalf("%s: gain %d ms from edge = %.3f, want qsin %.3f", path, offset, got, want)
			}
		}
	}
}

func TestMusicSplitPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	sql := func(q string, args ...any) {
		t.Helper()
		if _, err := s.db.Exec(ctx, q, append([]any{pgx.QueryExecModeSimpleProtocol}, args...)...); err != nil {
			t.Fatal(err)
		}
	}
	sql(`INSERT INTO libraries(id,name) VALUES ('lib','Local'),('links','Links'),('remote','Remote');
	INSERT INTO music_library_storage(library_id,mode) VALUES ('links','hardlink');
	INSERT INTO drive_accounts(id,name,scope_mode,client_id) VALUES('drive','Cloud','drive_file','example');
	INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name) VALUES('remote','drive','root','Drive');
	INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
	SELECT id,id,'fixture.flac',1,1,'','','{"status":"available"}' FROM libraries WHERE id IN ('links','remote')`)
	for _, role := range []string{"manager", "editor", "viewer"} {
		sql(`INSERT INTO users(id,username,password_hash,profile) VALUES($1,$1,'x','user');
		INSERT INTO user_library_access(user_id,library_id,role,displayed) SELECT $1,id,$1,true FROM libraries;
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($2,$1,now()+interval '1 hour')`, role, tokenHash(role))
	}
	call := newSplitTestAPI(t, s)
	post := func(id, action string, input object, status int) object {
		t.Helper()
		return call("manager", "manage/tracks/"+id+"/"+action, input, status)
	}
	get := func(path string) object { t.Helper(); return call("viewer", path, nil, 200) }
	for lib, code := range map[string]string{"remote": "remote_storage_read_only", "links": "managed_copy_required"} {
		for _, action := range []string{"split/analyze", "split", "unsplit"} {
			if res := post(lib, action, object{}, 409); res["detail"] != code {
				t.Fatal(res)
			}
		}
	}
	dir := t.TempDir()
	const medley = "她+我们不能失去信仰+1990年的春天 (2012 Live)"
	for _, fixture := range []struct{ name, title, album, number, audio string }{
		{"hidden.flac", "正曲", "录音室", "9", "aevalsrc='0.3*sin(2*PI*330*t)*(1-between(t,20,24)-between(t,44,48))':s=44100:d=68"},
		{"live.flac", medley, "现场", "1", "aevalsrc='sin(2*PI*360*t)*(0.3-0.27*between(t,44,48)-0.27*between(t,94,98))':s=44100:d=145"},
		{"next.flac", "下一首", "现场", "2", "sine=frequency=660:duration=6"},
	} {
		splitFFmpeg(t, "-f", "lavfi", "-i", fixture.audio, "-ac", "2", "-sample_fmt", "s32", "-metadata", "title="+fixture.title, "-metadata", "track="+fixture.number,
			"-metadata", "album="+fixture.album, "-metadata", "artist=合成艺人", "-metadata", "genre=Jazz", "-metadata", "date=2012", filepath.Join(dir, fixture.name))
	}
	if err := importMusic(ctx, s.db, s.media.Name(), "lib", dir); err != nil {
		t.Fatal(err)
	}
	sql("UPDATE tracks SET cover_path='cover.png',metadata=metadata||'{\"has_cover\":true}' WHERE library_id='lib'")
	for _, title := range []string{"正曲", medley} {
		var id, album, path string
		var before []byte
		if err := s.db.QueryRow(ctx, `SELECT id,metadata->>'album_id',relative_path,metadata FROM tracks WHERE metadata->>'title'=$1`, title).Scan(&id, &album, &path, &before); err != nil {
			t.Fatal(err)
		}
		hidden := title == "正曲"
		source := filepath.Join(dir, "live.flac")
		if hidden {
			source = filepath.Join(dir, "hidden.flac")
			for _, action := range []string{"split/analyze", "split", "unsplit"} {
				for _, role := range []string{"editor", "viewer"} {
					call(role, "manage/tracks/"+id+"/"+action, object{}, 403)
				}
			}
			if err := s.media.Link(path, "extra-link.flac"); err != nil {
				t.Fatal(err)
			}
			post(id, "split/analyze", object{}, 409)
			if err := s.media.Remove("extra-link.flac"); err != nil {
				t.Fatal(err)
			}
			sql("UPDATE tracks SET trashed=true WHERE id=$1", id)
			post(id, "split/analyze", object{}, 409)
			sql("UPDATE tracks SET trashed=false WHERE id=$1", id)
			for _, bad := range []any{0, 1, 9, 2.5} {
				post(id, "split/analyze", object{"expected_parts": bad}, 422)
			}
		}
		original, err := os.ReadFile(source)
		if err != nil {
			t.Fatal(err)
		}
		start := time.Now()
		a := post(id, "split/analyze", object{}, 200)
		elapsed := time.Since(start)
		t.Logf("%s analyze %v, mode=%s, segments=%v, trims=%v", title, elapsed, a["mode"], a["segments"], a["trimmed_silences"])
		segments := remoteItems(a["segments"])
		if elapsed >= time.Second || len(segments) != 3 || len(remoteItems(a["waveform"])) != 120 || a["track_id"] != id {
			t.Fatal(a)
		}
		near := func(v any, want, tolerance int) bool {
			diff := int(v.(float64)) - want
			return diff >= -tolerance && diff <= tolerance
		}
		if hidden {
			trims := remoteItems(a["trimmed_silences"])
			if a["mode"] != "silence" || a["numbering_default"] != "sequential" || len(trims) != 2 {
				t.Fatal(a)
			}
			for i, v := range trims {
				trim := remoteObject(v)
				if !near(trim["start_ms"], 20000+i*24000, 20) || !near(trim["duration_ms"], 4000, 40) ||
					remoteObject(segments[i])["end_ms"] != trim["start_ms"] || remoteObject(segments[i+1])["start_ms"] != trim["end_ms"] {
					t.Fatal(a)
				}
			}
		} else {
			if a["mode"] != "medley" || a["numbering_default"] != "subtrack" || !near(remoteObject(segments[0])["end_ms"], 46000, 1100) || !near(remoteObject(segments[1])["end_ms"], 96000, 1100) {
				t.Fatal(a)
			}
		}
		var input []object
		for i, v := range segments {
			seg := remoteObject(v)
			if hidden {
				if seg["track_number"] != float64(9+i) || seg["part_number"] != nil {
					t.Fatal(seg)
				}
				seg["title"] = []string{"正曲", "彩蛋一", "彩蛋二"}[i]
			} else if seg["track_number"] != float64(1) || seg["part_number"] != float64(i+1) || seg["version"] != "2012 Live" || seg["title"] != []string{"她", "我们不能失去信仰", "1990年的春天"}[i] {
				t.Fatal(seg)
			}
			input = append(input, object{"title": seg["title"], "version": seg["version"], "start_ms": seg["start_ms"], "end_ms": seg["end_ms"]})
		}
		if !hidden {
			if res := post(id, "split", object{"numbering": "sequential", "segments": input}, 409); res["detail"] != "split_track_number_occupied" {
				t.Fatal(res)
			}
			// Both 15 s fades may meet exactly, relative to a nonzero cut.
			dual := object{"title": "双向", "start_ms": 8000, "end_ms": 38000, "fade_in_ms": 15000, "fade_out_ms": 15000}
			post(id, "split", object{"numbering": "subtrack", "segments": []object{dual, input[1]}}, 200)
			var rel string
			if err := s.db.QueryRow(ctx, `SELECT relative_path FROM tracks WHERE metadata->>'split_source_id'=$1 AND metadata->>'part_number'='1'`, id).Scan(&rel); err != nil {
				t.Fatal(err)
			}
			checkSplitFade(t, filepath.Join(s.media.Name(), rel), 30000, 15000, 15000)
			post(id, "unsplit", object{}, 200)
		} else {
			for _, invalid := range []object{
				{"numbering": "other", "segments": input},
				{"numbering": "subtrack", "segments": input[:1]},
				{"numbering": "subtrack", "segments": [13]object{}},
			} {
				post(id, "split", invalid, 422)
			}
			for _, bad := range []object{{"start_ms": nil}, {"start_ms": -1}, {"start_ms": 19999}, {"end_ms": 26000}, {"end_ms": 69000}, {"title": " "}, {"version": strings.Repeat("长", 81)}} {
				part := object{"title": "第二段", "start_ms": 24000, "end_ms": 44000}
				for k, v := range bad {
					part[k] = v
				}
				post(id, "split", object{"numbering": "subtrack", "segments": []object{input[0], part}}, 422)
			}
			for _, bad := range [][2]any{
				{-1, 0}, {0, -1}, {15001, 0}, {0, 15001}, {10000, 10001},
				{0.5, 0}, {0, "1000"}, {true, 0}, {0, nil},
			} {
				part := object{"title": "第二段", "start_ms": 24000, "end_ms": 44000, "fade_in_ms": bad[0], "fade_out_ms": bad[1]}
				res := post(id, "split", object{"numbering": "subtrack", "segments": []object{input[0], part}}, 422)
				if res["detail"] != "invalid_split_fade" {
					t.Fatalf("fade %v: %v", bad, res)
				}
			}
			input[0]["fade_out_ms"] = 2000
			input[1]["fade_in_ms"], input[1]["fade_out_ms"] = 0, 0
			input[2]["fade_in_ms"] = 1000
		}
		req := object{"numbering": a["numbering_default"], "segments": input}
		if hidden {
			// Fail the second insert after publication. No part of the group may survive.
			folder, err := s.media.OpenRoot(filepath.Dir(path))
			if err != nil {
				t.Fatal(err)
			}
			defer folder.Close()
			beforeFiles, err := fs.ReadDir(folder.FS(), ".")
			if err != nil {
				t.Fatal(err)
			}
			sql(`ALTER TABLE tracks ADD CONSTRAINT reject_second CHECK (metadata->>'title'<>'彩蛋一')`)
			post(id, "split", req, 500)
			sql("ALTER TABLE tracks DROP CONSTRAINT reject_second")
			afterFiles, err := fs.ReadDir(folder.FS(), ".")
			if err != nil || len(beforeFiles) != len(afterFiles) || get("albums/" + album + "/tracks")["total"] != float64(1) {
				t.Fatal("partial split survived rollback", err, afterFiles)
			}
		}
		start = time.Now()
		result := post(id, "split", req, 200)
		t.Logf("%s generate %v", title, time.Since(start))
		items := remoteItems(result["items"])
		if result["mother_track_id"] != id || len(items) != 3 {
			t.Fatal(result)
		}
		post(id, "split", req, 409)
		child := stringField(remoteObject(items[1]), "id")
		post(child, "split", req, 409)
		var files []string
		for i, v := range items {
			item := remoteObject(v)
			if item["title"] != input[i]["title"] || item["split_source_id"] != id || item["album_id"] != album || item["cover_id"] == nil || item["release_date"] != "2012" || stringList(item["genres"])[0] != "Jazz" {
				t.Fatal(item)
			}
			var rel string
			if err = s.db.QueryRow(ctx, "SELECT relative_path FROM tracks WHERE id=$1", item["id"]).Scan(&rel); err != nil {
				t.Fatal(err)
			}
			files = append(files, rel)
			dest := filepath.Join(s.media.Name(), rel)
			seg := remoteObject(segments[i])
			track, part := 1, fmt.Sprint(i+1)
			if hidden {
				track, part = 9+i, ""
			}
			assertSplitFile(t, dest, "flac", "flac", input[i], track, part)
			duration := int(seg["end_ms"].(float64) - seg["start_ms"].(float64))
			if hidden && i == 0 {
				checkSplitFade(t, dest, duration, 0, 2000)
				continue
			}
			if hidden && i == 2 {
				checkSplitFade(t, dest, duration, 1000, 0)
				continue
			}
			startSample := int64(seg["start_ms"].(float64)) * 44100 / 1000
			endSample := int64(seg["end_ms"].(float64)) * 44100 / 1000
			ref := splitFFmpeg(t, "-i", source, "-af", fmt.Sprintf("atrim=start_sample=%d:end_sample=%d", startSample, endSample), "-c:a", "pcm_s32le", "-f", "md5", "-")
			if got := splitFFmpeg(t, "-i", dest, "-c:a", "pcm_s32le", "-f", "md5", "-"); !bytes.Equal(got, ref) {
				t.Fatalf("segment %d PCM: %s want %s", i, got, ref)
			}
		}
		list := "albums/" + album + "/tracks"
		full := get(list)
		folded := get(list + "?fold_editions=1")
		rows := remoteItems(folded["items"])
		group := remoteObject(remoteObject(rows[0])["split_group"])
		want := 3
		if !hidden {
			want++
		}
		if len(rows) != want || full["total"] != float64(want+1) || remoteObject(group["mother_track"])["id"] != id || len(stringList(group["child_ids"])) != 3 || remoteObject(remoteItems(folded["discs"])[0])["track_count"] != float64(want) {
			t.Fatal(folded)
		}
		for i, v := range items {
			if remoteObject(rows[i])["id"] != remoteObject(v)["id"] {
				t.Fatal(rows)
			}
		}
		if !hidden && remoteObject(rows[3])["track_number"] != float64(2) {
			t.Fatal(rows)
		}
		paged := get("tracks?fold_editions=1&album_id=" + album + "&sort=track_number&offset=1&limit=1")
		if paged["total"] != float64(want) || remoteObject(remoteItems(paged["items"])[0])["id"] != child {
			t.Fatal(paged)
		}
		target := id
		if hidden {
			target = child
			sql("UPDATE tracks SET trashed=true WHERE id=$1", child)
			post(id, "unsplit", object{}, 409)
			if get(list + "?fold_editions=1")["total"] != float64(3) {
				t.Fatal("incomplete split hid master")
			}
			sql("UPDATE tracks SET trashed=false WHERE id=$1", child)
		}
		start = time.Now()
		post(target, "unsplit", object{}, 200)
		t.Logf("%s undo %v", title, time.Since(start))
		for _, rel := range files {
			if _, err = s.media.Stat(rel); !os.IsNotExist(err) {
				t.Fatal("orphan", rel, err)
			}
		}
		var restored []byte
		if err = s.db.QueryRow(ctx, "SELECT metadata FROM tracks WHERE id=$1", id).Scan(&restored); err != nil || !bytes.Equal(before, restored) {
			t.Fatal("mother metadata changed", err)
		}
		if get(list)["total"] != float64(want-2) {
			t.Fatal("children not deleted")
		}
		for _, name := range []string{source, filepath.Join(s.media.Name(), path)} {
			if data, err := os.ReadFile(name); err != nil || !bytes.Equal(original, data) {
				t.Fatal("source or master changed", err)
			}
		}
	}
}

func TestAlbumEditionsPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('viewer','v','x','user');
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'viewer',now()+interval '1 hour');
		INSERT INTO libraries(id,name) VALUES ('lib','Local');
		INSERT INTO user_library_access(user_id,library_id,role,displayed) VALUES ('viewer','lib','viewer',true);
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		SELECT id,'lib',id,1,1,id,'',jsonb_build_object('status','available','album_id','album','title',CASE WHEN disc=2 THEN '双段曲' ELSE '人民不需要自由' END,
			'track_number',7,'disc_number',disc,'part_number',part,'duration_ms',duration,'version',edition)
		FROM (VALUES ('a',NULL::int,NULL::int,312000,NULL::text),('b',1,NULL,232000,'人工纯享版'),
			('c',2,2,10000,NULL),('d',2,1,20000,NULL)) t(id,disc,part,duration,edition)`, pgx.QueryExecModeSimpleProtocol, tokenHash("viewer")); err != nil {
		t.Fatal(err)
	}
	call := newSplitTestAPI(t, s)
	get := func(path string) object { t.Helper(); return call("viewer", path, nil, 200) }
	for _, path := range []string{"albums/album/tracks", "tracks?fold_editions=1", "tracks?album_id=album"} {
		if got := get(path); got["total"] != float64(4) {
			t.Fatal(got)
		}
	}
	for _, path := range []string{"albums/album/tracks?fold_editions=1", "tracks?album_id=album&sort=track_number&fold_editions=1"} {
		page := get(path)
		items := remoteItems(page["items"])
		discs := remoteItems(page["discs"])
		if len(items) != 3 || page["total"] != float64(3) || len(discs) != 2 || remoteObject(discs[0])["duration_ms"] != float64(232000) || remoteObject(discs[1])["offset"] != float64(1) {
			t.Fatal(page)
		}
		first := remoteObject(items[0])
		alts := remoteItems(first["alternates"])
		if first["id"] != "b" || first["version"] != "人工纯享版" || len(alts) != 1 || remoteObject(alts[0])["id"] != "a" || remoteObject(alts[0])["duration_ms"] != float64(312000) {
			t.Fatal(first)
		}
		if remoteObject(items[1])["id"] != "d" || remoteObject(items[2])["id"] != "c" {
			t.Fatal(items)
		}
	}
	index, err := s.agentInspectionContext(ctx, user{ID: "viewer", Profile: "user"}, "lib")
	if err != nil {
		t.Fatal(err)
	}
	for _, track := range index.tracks {
		got := agentInspectTrack(track, index, []string{"track_number_conflict", "same_title_versions"})
		if len(got["issues"].([]string)) != 0 {
			t.Fatalf("false conflict on %s: %v", track.ID, got)
		}
	}
}

// A stream-copy split must preserve compressed packets, even across a non-frame-aligned cut.
func TestMusicSplitStreamCopyPostgres(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES ('owner','admin','x','owner');
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 hour');
		INSERT INTO libraries(id,name) VALUES ('lib','Local');
		INSERT INTO user_library_access(user_id,library_id,role) VALUES ('owner','lib','manager')`, pgx.QueryExecModeSimpleProtocol, tokenHash("owner")); err != nil {
		t.Fatal(err)
	}
	packets := func(path string) []byte {
		t.Helper()
		return splitFFmpeg(t, "-i", path, "-map", "0:a:0", "-c:a", "copy", "-f", "data", "-")
	}
	for _, tc := range []struct {
		format, encoder, codec string
	}{
		{"m4a", "aac", "aac"}, {"mp3", "libmp3lame", "mp3"},
		{"ogg", "libvorbis", "vorbis"}, {"opus", "libopus", "opus"},
		{"m4a", "alac", "alac"}, {"wav", "pcm_s24le", "pcm_s24le"},
	} {
		t.Run(tc.codec, func(t *testing.T) {
			call := newSplitTestAPI(t, s)
			dir := t.TempDir()
			source := filepath.Join(dir, "01-1.stream."+tc.format)
			args := []string{"-f", "lavfi", "-i", "sine=f=480:d=14", "-c:a", tc.encoder, "-metadata", "track=1", "-metadata", "album=" + tc.codec}
			if tc.codec == "mp3" {
				args = append(args, "-b:a", "160k")
			}
			splitFFmpeg(t, append(args, source)...)
			if err := importMusic(ctx, s.db, s.media.Name(), "lib", dir); err != nil {
				t.Fatal(err)
			}
			id := importID("lib", dir, filepath.Base(source))
			base := "manage/tracks/" + id
			analysis := call("owner", base+"/split/analyze", object{"expected_parts": 2}, 200)
			segments := []object{
				{"title": "甲", "start_ms": 0, "end_ms": 6789},
				{"title": "乙", "version": "剪辑版", "start_ms": 6789, "end_ms": analysis["duration_ms"]},
			}
			original := packets(source)
			req := object{"numbering": "subtrack", "segments": segments}
			fades := []int{1500}
			if tc.codec == "mp3" || tc.codec == "aac" {
				segments[0]["fade_out_ms"] = 6790
				if res := call("owner", base+"/split", req, 422); res["detail"] != "invalid_split_fade" {
					t.Fatal(res)
				}
				fades = []int{0, 1500}
			}
			for _, fade := range fades {
				segments[0]["fade_out_ms"] = fade
				result := call("owner", base+"/split", req, 200)
				items := remoteItems(result["items"])
				if len(items) != 2 {
					t.Fatal(result)
				}
				for i, child := range items {
					var path string
					if err := s.db.QueryRow(ctx, `SELECT relative_path FROM tracks WHERE id=$1`, remoteObject(child)["id"]).Scan(&path); err != nil {
						t.Fatal(err)
					}
					dest := filepath.Join(s.media.Name(), path)
					assertSplitFile(t, dest, tc.format, tc.codec, segments[i], 1, fmt.Sprint(i+1))
					if i == 0 && fade > 0 {
						checkSplitFade(t, dest, 6789, 0, fade)
						continue
					}
					splitFFmpeg(t, "-i", dest, "-f", "null", "-")
					data := packets(dest)
					if len(data) < len(original)/3 || len(data) > 2*len(original)/3 || !bytes.Contains(original, data) {
						t.Fatalf("%s track %d: stream packets changed", tc.format, i)
					}
				}
				call("owner", base+"/unsplit", object{}, 200)
			}
		})
	}
}

func TestMusicSplitOutsideTransactionAndLimiter(t *testing.T) {
	ctx, fixture := isolatedContractServer(t)
	config := fixture.db.Config()
	config.MaxConns = 1
	db, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	s := &server{db: db, media: fixture.media, split: splitLimiter{limit: 1, wait: 80 * time.Millisecond}}
	splitFFmpeg(t, "-f", "lavfi", "-i", "sine=d=14", filepath.Join(s.media.Name(), "tone.flac"))
	info, err := s.media.Stat("tone.flac")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, `INSERT INTO users(id,username,password_hash,profile) VALUES('owner','owner','x','owner');
		INSERT INTO sessions(token_hash,user_id,expires_at) VALUES($1,'owner',now()+interval '1 hour');
		INSERT INTO libraries(id,name) VALUES('lib','Music');
		INSERT INTO user_library_access(user_id,library_id,role) VALUES('owner','lib','manager');
		INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata)
		VALUES('tone','lib','tone.flac',$2,$3,'','','{"title":"Tone","status":"available","format":"flac","duration_ms":14000,"track_number":1}')`,
		pgx.QueryExecModeSimpleProtocol, tokenHash("owner"), info.Size(), info.ModTime().UnixNano()); err != nil {
		t.Fatal(err)
	}
	call := newSplitTestAPI(t, s)
	reqBody := object{
		"numbering": "sequential",
		"segments": []object{
			{"title": "One", "start_ms": 0, "end_ms": 7000},
			{"title": "Two", "start_ms": 7000, "end_ms": 14000},
		},
	}

	// While Phase 2 holds the split slot, the single-connection pool must stay free,
	// a concurrent analyze must return 429 split_busy, and trashing the master must
	// abort Phase 3 cleanly with zero leftover files.
	entered := make(chan struct{}, 1)
	release := make(chan struct{})
	s.split.beforeRender = func() {
		entered <- struct{}{}
		<-release
	}
	done := make(chan object, 1)
	go func() {
		done <- call("owner", "manage/tracks/tone/split", reqBody, 409)
	}()
	<-entered
	if st := db.Stat(); st.AcquiredConns() != 0 {
		close(release)
		t.Fatalf("expected zero acquired DB conns during FFmpeg encode, got %d", st.AcquiredConns())
	}
	var one int
	if err := db.QueryRow(ctx, "SELECT 1").Scan(&one); err != nil || one != 1 {
		close(release)
		t.Fatalf("single-connection pool blocked during FFmpeg encode: %v", err)
	}
	if busy := call("owner", "manage/tracks/tone/split/analyze", object{}, 429); busy["detail"] != "split_busy" {
		close(release)
		t.Fatalf("expected split_busy, got %v", busy)
	}
	if _, err := db.Exec(ctx, "UPDATE tracks SET trashed=true WHERE id='tone'"); err != nil {
		close(release)
		t.Fatal(err)
	}
	close(release)
	if res := <-done; res["detail"] != "managed_copy_unavailable" {
		t.Fatalf("expected managed_copy_unavailable after mid-encode trash, got %v", res)
	}
	entries, err := fs.ReadDir(s.media.FS(), ".")
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if entry.Name() != "tone.flac" {
			t.Fatalf("unexpected leftover file after aborted split: %s", entry.Name())
		}
	}

	// Verify limiter slot was released cleanly.
	if _, err := db.Exec(ctx, "UPDATE tracks SET trashed=false WHERE id='tone'"); err != nil {
		t.Fatal(err)
	}
	s.split.beforeRender = nil
	call("owner", "manage/tracks/tone/split/analyze", object{}, 200)
}

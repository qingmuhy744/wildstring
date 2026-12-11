package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestMusicImportOrganizationConflict(t *testing.T) {
	ctx, s := isolatedContractServer(t)
	if _, err := s.db.Exec(ctx, `INSERT INTO libraries(id,name) VALUES('library','Fixture')`); err != nil {
		t.Fatal(err)
	}
	folder := filepath.Join("imported", importID("library"))
	if err := s.media.MkdirAll(folder, 0700); err != nil {
		t.Fatal(err)
	}
	initial := filepath.Join(folder, "initial.mp3")
	if err := s.media.WriteFile(initial, []byte("new fixture"), 0600); err != nil {
		t.Fatal(err)
	}
	desired := filepath.Join(folder, "Artist", "Album", "CD01", "01 - Song.mp3")
	if err := s.media.MkdirAll(filepath.Dir(desired), 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.media.WriteFile(desired, []byte("existing fixture"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO tracks(id,library_id,relative_path,size_bytes,mtime_ns,sort_key,search_text,metadata) VALUES('track','library',$1,11,0,'song','song','{"title":"Song","artists":["Artist"],"album_artists":["Artist"],"album":"Album","track_number":1,"status":"available","duration_ms":1000}')`, initial); err != nil {
		t.Fatal(err)
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback(ctx)
	finish, err := organizeImportedMusic(ctx, tx, s.media.Name(), "library", "track", initial, strings.Repeat("a", 64))
	if err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(ctx); err != nil {
		finish(false)
		t.Fatal(err)
	}
	finish(true)
	var actual string
	if err := s.db.QueryRow(ctx, `SELECT relative_path FROM tracks WHERE id='track'`).Scan(&actual); err != nil {
		t.Fatal(err)
	}
	expected := filepath.Join(folder, "Artist", "Album", "CD01", "01 - Song [aaaaaaaa].mp3")
	if actual != expected {
		t.Fatalf("got %q want %q", actual, expected)
	}
	if data, err := s.media.ReadFile(desired); err != nil || string(data) != "existing fixture" {
		t.Fatal("existing file changed", err)
	}
	if data, err := s.media.ReadFile(actual); err != nil || string(data) != "new fixture" {
		t.Fatal("new file lost", err)
	}
	if _, err := s.media.Stat(initial); !os.IsNotExist(err) {
		t.Fatal("old managed file still exists", err)
	}
}

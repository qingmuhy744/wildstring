package main

import (
	"cmp"
	"context"
	"net/http"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

// Sessions keep the interactive editor's direct save. An external credential
// can only submit the same proposal that create_draft would submit.
func (s *server) uploadMediaCover(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	bearer := r.Header.Get("Authorization") != ""
	if bearer {
		if err := s.agentRequireScope(r, u, "drafts:write"); err != nil {
			return err
		}
	}
	book, podcast := r.PathValue("book"), r.PathValue("show")
	var body struct {
		LibraryID string `json:"library_id"`
		AssetID   string `json:"upload_asset_id"`
	}
	jsonBody := strings.HasPrefix(r.Header.Get("Content-Type"), "application/json")
	if jsonBody {
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		if body.AssetID == "" {
			return failure(422, "agent_invalid_input")
		}
	}
	library := r.URL.Query().Get("library_id")
	if bearer {
		library = selectedLibrary(r)
	}
	if body.LibraryID != "" {
		if library != "" && library != body.LibraryID {
			return failure(422, "agent_invalid_input")
		}
		library = body.LibraryID
	}
	target, name, err := mediaCoverTarget(ctx, s.db, u.ID, library, book, podcast, false)
	if err != nil {
		return err
	}
	var data []byte
	if jsonBody {
		data, err = s.readCoverAsset(ctx, u, body.AssetID)
		if err != nil {
			return err
		}
	} else {
		data, err = readCoverUpload(w, r, book != "")
		if err != nil {
			return err
		}
		if bearer {
			asset, err := s.stageCoverAsset(ctx, u, data)
			if err != nil {
				return err
			}
			body.AssetID = asset.ID
		}
	}
	if bearer {
		title := "更换书籍封面"
		if podcast != "" {
			title = "更换播客封面"
		}
		doc, err := s.saveUploadedCoverDraft(ctx, u, title, body.AssetID, data, []agentCoverTarget{target}, object{"title": name}, nil)
		if err != nil {
			return err
		}
		result, err := s.agentMaybeAutoApply(r, u, doc["id"].(string), "cover", doc)
		if err != nil {
			return err
		}
		writeJSON(w, 200, result)
		return nil
	}
	var path string
	if book != "" {
		path, err = s.saveBookCover(ctx, target.LibraryID, data)
	} else {
		path = "provider-covers/" + tokenHash(string(data)) + ".jpg"
		err = publishPortableAsset(s.media, path, data)
	}
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	target, _, err = mediaCoverTarget(ctx, tx, u.ID, target.LibraryID, book, podcast, true)
	if err != nil {
		return err
	}
	if err = updateMediaCover(ctx, tx, u.ID, target, &path); err != nil {
		return err
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	if book != "" {
		if target.CoverPath != nil && *target.CoverPath != path {
			s.removeUnusedBookCover(r, target.LibraryID, *target.CoverPath)
		}
		s.exportChangedBook(r, book)
	}
	writeJSON(w, 200, object{"id": cmp.Or(book, podcast)})
	return nil
}

func (s *server) saveBookCover(ctx context.Context, library string, data []byte) (string, error) {
	root, closeStorage, err := s.bookStorageRoot(ctx, library)
	if err != nil {
		return "", err
	}
	defer closeStorage()
	path := "books/" + library + "/covers/" + tokenHash(string(data)) + ".jpg"
	return path, publishPortableAsset(root, path, data)
}

func updateMediaCover(ctx context.Context, tx pgx.Tx, actor string, target agentCoverTarget, path *string) error {
	kind, id := "book", target.BookID
	var err error
	if id != "" {
		_, err = tx.Exec(ctx, `UPDATE books SET cover_path=$2, metadata_version=metadata_version+1 WHERE id=$1 AND library_id=$3`, id, path, target.LibraryID)
	} else {
		kind, id = "podcast", target.PodcastID
		_, err = tx.Exec(ctx, `UPDATE podcast_library_shows SET cover_path=$2,cover_version=cover_version+1 WHERE show_id=$1 AND library_id=$3`, id, path, target.LibraryID)
	}
	if err != nil {
		return err
	}
	var before, after string
	if target.CoverPath != nil {
		before = filepath.Base(*target.CoverPath)
	}
	if path != nil {
		after = filepath.Base(*path)
	}
	return auditSharing(ctx, tx, user{ID: actor}, kind, target.LibraryID, "cover", id, object{"before": before, "after": after})
}

func (s *server) revertMediaCover(ctx context.Context, tx pgx.Tx, u user, draftID string, target agentCoverTarget, applied string, alias map[string]agentRevertAlias) error {
	current, _, err := mediaCoverTarget(ctx, tx, u.ID, target.LibraryID, target.BookID, target.PodcastID, true)
	if err != nil {
		return err
	}
	id := cmp.Or(target.BookID, target.PodcastID)
	key := "cover:" + target.LibraryID + ":" + target.BookID + ":" + target.PodcastID
	expected, logical := target.MetadataVersion+1, current.MetadataVersion
	if entry, ok := alias[key]; ok && entry.physical == logical {
		logical = entry.logical
	}
	if logical != expected || current.CoverPath == nil || *current.CoverPath != applied {
		return agentRevertConflict{ObjectID: id, Reason: "version_conflict", Expected: expected, Current: &logical}
	}
	if target.CoverPath != nil {
		root := s.media
		if target.BookID != "" {
			var release func()
			root, release, err = s.bookStorageRoot(ctx, target.LibraryID)
			if err != nil {
				return err
			}
			defer release()
		}
		if _, err = root.Stat(*target.CoverPath); err != nil {
			return failure(409, "cover_snapshot_unavailable")
		}
	}
	if err = updateMediaCover(ctx, tx, u.ID, current, target.CoverPath); err != nil {
		return err
	}
	alias[key] = agentRevertAlias{logical: target.MetadataVersion, physical: current.MetadataVersion + 1}
	_, err = tx.Exec(ctx, `INSERT INTO go_agent_draft_audit(user_id,draft_id,action,object_id) VALUES($1,$2,'revert',$3)`, u.ID, draftID, id)
	return err
}

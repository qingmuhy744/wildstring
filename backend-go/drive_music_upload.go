package main

import (
	"errors"
	"net/http"
	"net/url"
	"os"
	"path"
	"strings"

	"github.com/jackc/pgx/v5"
)

func (d *driveService) uploadDriveMusic(w http.ResponseWriter, r *http.Request, u user, library, accountID, remoteFolder string,
	source *os.Root, relative string, size int64, lyrics bool) error {
	if err := userOwner(u); err != nil {
		return err
	}
	account, err := d.account(r, accountID)
	if err != nil {
		return err
	}
	if account.ScopeMode != "drive_file" {
		return failure(409, "remote_storage_read_only")
	}
	driveSyncMutex.Lock()
	defer driveSyncMutex.Unlock()
	ctx := r.Context()
	input, err := source.Open(relative)
	if err != nil {
		return err
	}
	defer input.Close()
	filename := path.Base(relative)
	file := driveFile{Name: filename}
	var tags object
	var lyricPayload object
	var trackID string
	contentType := "text/plain"
	if lyrics {
		lyricPayload, err = readSidecar(source, relative)
		if err != nil || lyricPayload == nil {
			return failure(422, "invalid_lyrics")
		}
		stem := strings.TrimSuffix(relative, path.Ext(relative))
		err = d.s.db.QueryRow(ctx, `SELECT id FROM tracks WHERE library_id=$1 AND metadata->>'status'='available'
		 AND lower(regexp_replace(metadata->>'relative_path','\.[^.]+$',''))=lower($2) ORDER BY id LIMIT 1`, library, stem).Scan(&trackID)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
	} else {
		tags, err = readDriveMusicTags(r, input, file)
		if err != nil {
			return failure(422, "metadata_invalid")
		}
		tags["relative_path"] = relative
		if artist := trimText(r.FormValue("override_artist"), 256); artist != "" {
			tags["artists"], tags["artist_credit"] = musicTagList(artist), artist
		}
		if album := trimText(r.FormValue("override_album"), 256); album != "" {
			tags["album"] = album
		}
		contentType = mediaTypes[remoteText(tags["format"])].media
	}
	if folder := path.Dir(relative); folder != "." {
		for _, component := range strings.Split(folder, "/") {
			remoteFolder, err = d.driveUploadFolder(r, account, remoteFolder, component)
			if err != nil {
				return err
			}
		}
	}
	upload, err := d.uploadDriveFile(r, account, remoteFolder, filename, contentType, input, size)
	if err != nil {
		return err
	}
	if lyrics && trackID != "" {
		var tx pgx.Tx
		tx, err = d.s.db.Begin(ctx)
		if err == nil {
			defer tx.Rollback(ctx)
			if err = updateDriveObservedLyrics(ctx, tx, trackID, lyricPayload); err == nil {
				err = tx.Commit(ctx)
			}
		}
	} else if !lyrics {
		file.ID = upload.id
		trackID, err = d.saveDriveMusicTrack(r, library, "", file, upload.version, tags)
	}
	if err != nil {
		d.discardUploadedBook(r, upload)
		return err
	}
	result := object{"status": "imported", "id": trackID, "filename": filename, "relative_path": relative, "target_path": relative}
	if lyrics {
		result["kind"] = "sidecar"
	} else {
		d.s.providerWake.notify()
		for _, field := range []string{"title", "album", "duration_ms", "track_number", "disc_number"} {
			result[field] = tags[field]
		}
		result["artist"] = tags["artist_credit"]
	}
	writeJSON(w, 200, result)
	return nil
}

func (d *driveService) driveUploadFolder(r *http.Request, account driveAccount, parent, name string) (string, error) {
	if !driveIDPattern.MatchString(parent) {
		return "", failure(503, "remote_storage_invalid_response")
	}
	escaped := strings.NewReplacer(`\`, `\\`, `'`, `\'`).Replace(name)
	query := url.Values{"q": {"'" + parent + "' in parents and mimeType='" + driveFolderMIME + "' and name='" + escaped + "' and trashed=false"},
		"pageSize": {"2"}, "fields": {"files(id,name,mimeType),nextPageToken"}, "spaces": {"drive"}}
	var response struct {
		Files []driveFile `json:"files"`
		Next  string      `json:"nextPageToken"`
	}
	if err := d.driveJSON(r, account, "GET", driveFilesURL+"?"+query.Encode(), nil, &response); err != nil {
		return "", err
	}
	var folder driveFile
	switch {
	case len(response.Files) > 1 || response.Next != "":
		return "", failure(409, "remote_storage_folder_ambiguous")
	case len(response.Files) == 1:
		folder = response.Files[0]
	default:
		request := object{"name": name, "mimeType": driveFolderMIME, "parents": []string{parent}}
		if err := d.driveJSON(r, account, "POST", driveFilesURL+"?fields=id%2Cname%2CmimeType", request, &folder); err != nil {
			return "", err
		}
	}
	if !driveIDPattern.MatchString(folder.ID) || folder.MIME != driveFolderMIME {
		return "", failure(503, "remote_storage_invalid_response")
	}
	return folder.ID, nil
}

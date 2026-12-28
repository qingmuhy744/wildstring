package main

import (
	"errors"
	"io"
	"net/http"
	"path/filepath"
	"strings"

	"github.com/jackc/pgx/v5"
)

// Each upload is one book. A new folder keeps same-titled editions separate on resync.
func (s *server) uploadDriveAudiobook(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	library := r.PathValue("library")
	if err := s.requireBookLibraryManager(r, u, library); err != nil {
		return err
	}
	var accountID, root string
	err := s.db.QueryRow(r.Context(), "SELECT account_id,root_folder_id FROM drive_book_libraries WHERE library_id=$1", library).Scan(&accountID, &root)
	if errors.Is(err, pgx.ErrNoRows) {
		return failure(404, "remote_storage_library_not_found")
	}
	if err != nil {
		return err
	}
	d := &driveService{s: s, client: driveHTTPClient}
	account, err := d.account(r, accountID)
	if err != nil {
		return err
	}
	if account.ScopeMode != "drive_file" {
		return failure(409, "remote_storage_read_only")
	}
	if account.Status != "connected" {
		return failure(503, "remote_storage_auth_required")
	}
	parts, err := r.MultipartReader()
	if err != nil {
		return failure(422, "invalid_request")
	}
	driveSyncMutex.Lock()
	defer driveSyncMutex.Unlock()
	var folder driveFile
	var files []driveFile
	uploaded := map[string]bookAudioCopy{}
	committed := false
	defer func() {
		if !committed && folder.ID != "" {
			d.discardUploadedBook(r, &driveUploadedBook{account: account, id: folder.ID})
		}
	}()
	for {
		part, err := parts.NextPart()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil || part.FormName() != "file" {
			return failure(422, "invalid_request")
		}
		name := part.FileName()
		ext := strings.ToLower(filepath.Ext(name))
		if !bookAudioExtension(ext) {
			return failure(422, "audiobook_invalid")
		}
		audio, temp, err := d.stageDriveAudio(r.Context(), name, part)
		if err != nil {
			return err
		}
		if folder.ID == "" {
			title := audio.album
			if title == "" {
				title = strings.TrimSuffix(name, filepath.Ext(name))
			}
			payload := object{"name": title, "mimeType": driveFolderMIME, "parents": []string{root}}
			var created driveFile
			if err = d.driveJSON(r, account, "POST", driveFilesURL+"?fields=id%2Cname%2CmimeType", payload, &created); err != nil {
				temp.Close()
				return err
			}
			if !driveIDPattern.MatchString(created.ID) || created.MIME != driveFolderMIME {
				temp.Close()
				return failure(503, "remote_storage_invalid_response")
			}
			folder = created
		}
		media := mediaTypes[ext[1:]].media
		if ext == ".m4b" {
			media = "audio/mp4"
		}
		upload, err := d.uploadDriveFile(r, account, folder.ID, name, media, temp, audio.sizeBytes)
		temp.Close()
		if err != nil {
			return err
		}
		files = append(files, driveFile{ID: upload.id, Name: name, Version: upload.version})
		uploaded[upload.id] = audio
	}
	if len(files) == 0 {
		return failure(422, "audiobook_invalid")
	}
	if _, _, err = d.syncDriveBookAudio(r, account, library, folder.ID, folder.Name, files, uploaded); err != nil {
		return err
	}
	committed = true
	writeJSON(w, 201, object{"id": importID("drive-book-audio", library, folder.ID)})
	return nil
}

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
)

const driveUploadURL = "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id%2Cname%2CmimeType%2Cversion%2Csize"

type driveUploadedBook struct {
	account     driveAccount
	id, version string
}

func (d *driveService) beginBookUpload(r *http.Request, u user, library, name, contentType string, data []byte) (*driveUploadedBook, error) {
	var accountID, folderID string
	err := d.s.db.QueryRow(r.Context(), `SELECT l.account_id, coalesce(g.folder_id, l.root_folder_id)
		FROM drive_book_libraries l LEFT JOIN drive_book_groups g ON g.library_id=l.library_id AND g.book_id=$2
		WHERE l.library_id=$1`, library, r.PathValue("book")).Scan(&accountID, &folderID)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if u.Profile != "owner" {
		return nil, failure(403, "owner_required")
	}
	account, err := d.account(r, accountID)
	if err != nil {
		return nil, err
	}
	return d.uploadDriveFile(r, account, folderID, name, contentType, bytes.NewReader(data), int64(len(data)))
}

func (d *driveService) uploadDriveFile(r *http.Request, account driveAccount, folderID, name, contentType string, data io.ReaderAt, size int64) (*driveUploadedBook, error) {
	if account.ScopeMode != "drive_file" {
		return nil, failure(409, "remote_storage_read_only")
	}
	driveMutex.Lock()
	token, err := d.token(r, account, false)
	driveMutex.Unlock()
	if err != nil {
		return nil, err
	}
	metadata, err := json.Marshal(object{"name": name, "parents": []string{folderID}, "mimeType": contentType})
	if err != nil {
		return nil, err
	}
	request, err := http.NewRequestWithContext(r.Context(), "POST", driveUploadURL, bytes.NewReader(metadata))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Authorization", "Bearer "+token.AccessToken)
	request.Header.Set("Content-Type", "application/json; charset=UTF-8")
	request.Header.Set("X-Upload-Content-Type", contentType)
	request.Header.Set("X-Upload-Content-Length", strconv.FormatInt(size, 10))
	response, err := d.client.Do(request)
	if err != nil {
		return nil, failure(503, "remote_storage_unavailable")
	}
	response.Body.Close()
	if response.StatusCode != 200 {
		return nil, driveHTTPError(response.StatusCode)
	}
	location, err := url.Parse(response.Header.Get("Location"))
	if err != nil || location.Scheme != "https" || location.Host != "www.googleapis.com" || location.User != nil || location.Path != "/upload/drive/v3/files" || location.Query().Get("upload_id") == "" {
		return nil, failure(503, "remote_storage_invalid_response")
	}
	id, version, err := d.sendDriveUpload(r, account, location.String(), contentType, data, size)
	if err != nil {
		return nil, err
	}
	return &driveUploadedBook{account: account, id: id, version: version}, nil
}
func (d *driveService) sendDriveUpload(r *http.Request, a driveAccount, location, contentType string, data io.ReaderAt, size int64) (string, string, error) {
	var offset int64
	retries := 0
	noProgress := 0
	const chunk = 8 << 20
	query := false
	for {
		driveMutex.Lock()
		token, err := d.token(r, a, false)
		driveMutex.Unlock()
		if err != nil {
			return "", "", err
		}
		end := min(offset+chunk, size)
		var body io.Reader
		var contentRange string
		if query {
			body = bytes.NewReader(nil)
			contentRange = fmt.Sprintf("bytes */%d", size)
		} else {
			body = io.NewSectionReader(data, offset, end-offset)
			contentRange = fmt.Sprintf("bytes %d-%d/%d", offset, end-1, size)
		}
		request, err := http.NewRequestWithContext(r.Context(), "PUT", location, body)
		if err != nil {
			return "", "", err
		}
		if !query {
			request.ContentLength = end - offset
		}
		request.Header.Set("Authorization", "Bearer "+token.AccessToken)
		request.Header.Set("Content-Type", contentType)
		request.Header.Set("Content-Range", contentRange)
		response, requestErr := d.client.Do(request)
		if requestErr != nil || (response != nil && response.StatusCode >= 500) {
			if response != nil {
				response.Body.Close()
			}
			retries++
			if retries > 3 {
				return "", "", failure(503, "remote_storage_unavailable")
			}
			query = true
			continue
		}
		if response.StatusCode == 200 || response.StatusCode == 201 {
			var result driveFile
			err = json.NewDecoder(io.LimitReader(response.Body, 1<<20)).Decode(&result)
			response.Body.Close()
			if err != nil || !driveIDPattern.MatchString(result.ID) {
				return "", "", failure(503, "remote_storage_invalid_response")
			}
			version := result.Version
			if version == "" {
				version = result.Size
			}
			return result.ID, version, nil
		}
		if response.StatusCode == 308 {
			received := response.Header.Get("Range")
			response.Body.Close()
			var next int64
			if received != "" {
				prefix := strings.TrimPrefix(received, "bytes=0-")
				n, err := strconv.ParseInt(prefix, 10, 64)
				if err != nil || prefix == received || n < 0 || n >= size {
					return "", "", failure(503, "remote_storage_invalid_response")
				}
				next = n + 1
			}
			if next < offset || (!query && next == offset) {
				return "", "", failure(503, "remote_storage_invalid_response")
			}
			if next == offset {
				noProgress++
				if noProgress > 3 {
					return "", "", failure(503, "remote_storage_unavailable")
				}
			} else {
				noProgress = 0
			}
			offset = next
			query = false
			retries = 0
			if offset >= size {
				return "", "", failure(503, "remote_storage_invalid_response")
			}
			continue
		}
		status := response.StatusCode
		response.Body.Close()
		return "", "", driveHTTPError(status)
	}
}
func (d *driveService) discardUploadedBook(r *http.Request, upload *driveUploadedBook) {
	if upload == nil {
		return
	}
	response, err := d.request(r, upload.account, "DELETE", driveFilesURL+"/"+upload.id, nil, "")
	if err == nil {
		response.Body.Close()
	}
}

package main

import (
	"context"
	"mime"
	"net/http"
	"os"
)

// The default applies only to new saves. Each saved episode keeps its original account.
func (d *driveService) podcastStorage(w http.ResponseWriter, r *http.Request, u user) error {
	ctx := r.Context()
	if r.Method == http.MethodPut {
		var body struct {
			Account string `json:"account_id"`
			Folder  string `json:"folder_id"`
		}
		if err := readJSON(w, r, &body); err != nil {
			return err
		}
		var folder driveFile
		if body.Account != "" {
			a, err := d.account(r, body.Account)
			if err != nil {
				return err
			}
			if a.ScopeMode != "drive_file" {
				return failure(409, "remote_storage_read_only")
			}
			if a.Status != "connected" {
				return failure(503, "remote_storage_auth_required")
			}
			folder, err = d.driveStorageFolder(r, a, body.Folder, "WildString Podcasts")
			if err != nil {
				return err
			}
		} else if body.Folder != "" {
			return failure(422, "invalid_request")
		}
		if _, err := d.s.db.Exec(ctx, `UPDATE drive_server_settings SET podcast_account_id=nullif($1,''),podcast_folder_id=nullif($2,''),podcast_folder_name=nullif($3,'')`, body.Account, folder.ID, folder.Name); err != nil {
			return err
		}
	}
	var account, name *string
	var count int
	if err := d.s.db.QueryRow(ctx, `SELECT podcast_account_id,podcast_folder_name,(SELECT count(*) FROM drive_podcast_files) FROM drive_server_settings`).Scan(&account, &name, &count); err != nil {
		return err
	}
	writeJSON(w, 200, object{"account_id": account, "root_folder_name": name, "remote_episodes": count})
	return nil
}

func (s *server) uploadPodcast(ctx context.Context, temp, name, contentType string, size int64) (*driveUploadedBook, error) {
	var account, folder string
	if err := s.db.QueryRow(ctx, `SELECT coalesce(podcast_account_id,''),coalesce(podcast_folder_id,'') FROM drive_server_settings`).Scan(&account, &folder); err != nil || account == "" {
		return nil, err
	}
	d := &driveService{s: s, client: driveHTTPClient}
	r, err := http.NewRequestWithContext(ctx, http.MethodGet, "/", nil)
	if err != nil {
		return nil, err
	}
	a, err := d.account(r, account)
	if err != nil {
		return nil, err
	}
	f, err := s.media.Open(temp)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return d.uploadDriveFile(r, a, folder, name, contentType, f, size)
}

type podcastOrigin struct {
	upstream                            string
	drive                               *driveService
	account                             driveAccount
	id, version, extension, contentType string
	size                                int64
}

func (p podcastOrigin) serve(s *server, w http.ResponseWriter, r *http.Request, title string) error {
	if p.drive == nil {
		if p.upstream == "" {
			return failure(404, "episode_unavailable")
		}
		return s.serveRemoteEpisode(w, r, p.upstream, title)
	}
	w.Header().Set("Content-Type", p.contentType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "sandbox; default-src 'none'")
	if r.URL.Query().Get("download") == "1" {
		w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": title + p.extension}))
	}
	return p.drive.serveDriveMedia(w, r, p.account, "podcasts", p.account.ID, p.id, p.version, p.size)
}

func (p podcastOrigin) open(r *http.Request) (*os.File, func(), error) {
	return p.drive.openDriveTranscodeSource(r, p.account, "podcasts", p.account.ID, p.id, p.version, p.size)
}

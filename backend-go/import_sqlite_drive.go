package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"time"

	"github.com/jackc/pgx/v5"
)

type sqliteDriveTrack struct {
	FileID, Version, Path string
	Available             bool
}

func (imp *sqliteImporter) migrateMusicDrive(ctx context.Context, tx pgx.Tx) error {
	ok, err := imp.sqliteHasTable(ctx, "library_remote_storage")
	if err != nil || !ok {
		return err
	}
	if err = imp.migrateMusicDriveAccounts(ctx, tx); err != nil {
		return err
	}
	// A cursor is usable only with its corresponding directory snapshot.
	bindings, err := imp.sdb.QueryContext(ctx, `SELECT b.library_id,b.account_id,b.root_folder_id,b.root_folder_name,
		b.cache_max_mb,b.last_synced_at,b.changes_page_token,
		(SELECT json_group_object(file_id,json(metadata)) FROM remote_drive_tree t
		 WHERE t.collection='music' AND t.library_id=b.library_id HAVING count(*)>0)
		FROM library_remote_storage b WHERE b.collection='music'`)
	if err != nil {
		return err
	}
	defer bindings.Close()
	count := 0
	for bindings.Next() {
		var library, account, root, folder string
		var cache int
		var last sql.NullString
		var cursor, tree *string
		if err = bindings.Scan(&library, &account, &root, &folder, &cache, &last, &cursor, &tree); err != nil {
			return err
		}
		if !driveIDPattern.MatchString(root) {
			return fmt.Errorf("invalid Drive root folder for music library %s", library)
		}
		if tx != nil {
			_, err = tx.Exec(ctx, `INSERT INTO drive_music_libraries(library_id,account_id,root_folder_id,root_folder_name,
				cache_max_mb,last_synced_at,changes_cursor,file_tree)
				VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(library_id) DO NOTHING`, library, account, root, folder, cache, parseNullableTime(last), cursor, tree)
			if err != nil {
				return err
			}
		}
		count++
	}
	if err = bindings.Err(); err != nil {
		return err
	}
	imp.record("music", "drive_music_libraries", count, count, 0, "")
	files, err := imp.sdb.QueryContext(ctx, `SELECT o.entity_id,o.remote_file_id,o.remote_version,o.available,coalesce(json_extract(o.media_info,'$.path'),''),
		b.account_id=o.account_id AND t.library_id=o.library_id
		FROM remote_media_objects o JOIN tracks t ON t.id=o.entity_id
		LEFT JOIN library_remote_storage b ON b.library_id=o.library_id AND b.collection='music'
		WHERE o.collection='music' AND o.entity_kind='track'`)
	if err != nil {
		return err
	}
	defer files.Close()
	imp.driveTracks = map[string]sqliteDriveTrack{}
	for files.Next() {
		var id string
		var bound bool
		var file sqliteDriveTrack
		if err = files.Scan(&id, &file.FileID, &file.Version, &file.Available, &file.Path, &bound); err != nil {
			return err
		}
		if !bound || !driveIDPattern.MatchString(file.FileID) {
			return fmt.Errorf("invalid Drive binding for track %s", id)
		}
		imp.driveTracks[id] = file
	}
	if err = files.Err(); err != nil {
		return err
	}
	imp.record("music", "drive_music_files", len(imp.driveTracks), len(imp.driveTracks), 0, "")
	return nil
}

func (imp *sqliteImporter) migrateMusicDriveAccounts(ctx context.Context, tx pgx.Tx) error {
	rows, err := imp.sdb.QueryContext(ctx, `SELECT `+driveFields+`,secret_ref,token_ref FROM remote_storage_accounts
		WHERE id IN (SELECT account_id FROM library_remote_storage WHERE collection='music')`)
	if err != nil {
		return err
	}
	defer rows.Close()
	var source, target driveService
	count, reauthorize := 0, 0
	for rows.Next() {
		if count == 0 {
			data, err := os.OpenRoot(imp.opts.dataDir)
			if err != nil {
				return err
			}
			defer data.Close()
			source.s = &server{media: data}
			if tx != nil {
				media, err := os.OpenRoot(imp.opts.mediaDir)
				if err != nil {
					return err
				}
				defer media.Close()
				target.s = &server{media: media}
			}
		}
		var a driveAccount
		var created, updated sql.NullString
		var clientRef, tokenRef string
		if err = rows.Scan(&a.ID, &a.Name, &a.ScopeMode, &a.ClientID, &a.Email, &a.Subject, &a.Status, &a.LastError, &created, &updated, &a.Version, &clientRef, &tokenRef); err != nil {
			return err
		}
		if !validSecretRef(a.ID) || !validSecretRef(clientRef) || !validSecretRef(tokenRef) {
			return errors.New("invalid Drive account secret reference")
		}
		var client struct {
			ClientSecret string `json:"client_secret"`
		}
		if source.readSecret(clientRef, &client) != nil || client.ClientSecret == "" {
			return errors.New("missing or invalid Drive OAuth client secret in storage-secrets")
		}
		// Python stores the expiration as fractional Unix seconds.
		var token struct {
			Access  string  `json:"access_token"`
			Refresh string  `json:"refresh_token"`
			Expires float64 `json:"expires_at"`
		}
		if a.Status == "connected" && (source.readSecret(tokenRef, &token) != nil || token.Refresh == "") {
			a.Status = "auth_required"
			code := "remote_storage_auth_required"
			a.LastError = &code
		}
		if a.Status != "connected" {
			reauthorize++
		}
		count++
		if tx == nil {
			continue
		}
		now := time.Now()
		a.Created, a.Updated = parseSQLiteTime(created, now), parseSQLiteTime(updated, now)
		result, err := tx.Exec(ctx, `INSERT INTO drive_accounts(`+driveFields+`) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
			ON CONFLICT(id) DO NOTHING`, a.fields()...)
		if err != nil {
			return err
		}
		if result.RowsAffected() == 0 {
			continue
		}
		if err = target.saveSecret(a.ID+".client", client); err != nil {
			return errors.New("cannot store Drive OAuth client secret")
		}
		if a.Status == "connected" {
			if err = target.saveSecret(a.ID+".token", driveToken{AccessToken: token.Access, RefreshToken: token.Refresh, ExpiresAt: int64(token.Expires)}); err != nil {
				return errors.New("cannot store Drive authorization")
			}
		}
	}
	if err = rows.Err(); err != nil {
		return err
	}
	imp.record("music", "drive_accounts", count, count, 0, fmt.Sprintf("reauthorization required: %d", reauthorize))
	return nil
}

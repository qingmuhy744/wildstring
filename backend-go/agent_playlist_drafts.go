package main

import (
	"context"
	"errors"

	"github.com/jackc/pgx/v5"
)

type agentPlaylistTrack struct {
	ID      string
	Visible bool
}
type agentPlaylistState struct {
	ID, Name string
	Version  int
	Tracks   []agentPlaylistTrack
}

func agentPlaylist(ctx context.Context, db agentQueryer, u user, p agentPlaylistPayload, lock bool) (agentPlaylistState, error) {
	var state agentPlaylistState
	state.ID = p.PlaylistID
	var kind string
	query := `SELECT name,version,kind FROM playlists WHERE id=$1 AND user_id=$2`
	if lock {
		query += " FOR UPDATE"
	}
	err := db.QueryRow(ctx, query, p.PlaylistID, u.ID).Scan(&state.Name, &state.Version, &kind)
	if errors.Is(err, pgx.ErrNoRows) {
		return state, failure(404, "playlist_not_found")
	}
	if err != nil {
		return state, err
	}
	if kind != "manual" {
		return state, failure(409, "smart_playlist_tracks_readonly")
	}
	if p.PlaylistVersion == nil || *p.PlaylistVersion != state.Version {
		return state, failure(409, "playlist_version_conflict")
	}
	rows, err := db.Query(ctx, `SELECT pt.track_id,(l.enabled AND ($2='owner' OR EXISTS(SELECT 1 FROM user_library_access a WHERE a.user_id=$1 AND a.library_id=l.id)) AND t.metadata->>'status'='available') FROM playlist_tracks pt JOIN tracks t ON t.id=pt.track_id JOIN libraries l ON l.id=t.library_id WHERE pt.playlist_id=$3 ORDER BY pt.position,pt.track_id`, u.ID, u.Profile, p.PlaylistID)
	if err != nil {
		return state, err
	}
	defer rows.Close()
	state.Tracks = []agentPlaylistTrack{}
	for rows.Next() {
		var track agentPlaylistTrack
		if err = rows.Scan(&track.ID, &track.Visible); err != nil {
			return state, err
		}
		state.Tracks = append(state.Tracks, track)
	}
	return state, rows.Err()
}
func agentPlaylistBefore(ctx context.Context, db agentQueryer, u user, p agentPlaylistPayload, libraries ...string) (object, error) {
	ids := p.TrackIDs
	if p.Operation == "patch" {
		ids = append(append([]string{}, p.AddTrackIDs...), p.RemoveTrackIDs...)
	}
	if err := visibleDraftTracks(ctx, db, u, ids, libraries...); err != nil {
		return nil, err
	}
	if p.PlaylistID == "" {
		return object{}, nil
	}
	state, err := agentPlaylist(ctx, db, u, p, false)
	if err != nil {
		return nil, err
	}
	visible := []string{}
	set := map[string]bool{}
	for _, track := range state.Tracks {
		if track.Visible {
			visible = append(visible, track.ID)
			set[track.ID] = true
		}
	}
	if p.Operation == "patch" {
		for _, id := range p.RemoveTrackIDs {
			if !set[id] {
				return nil, failure(404, "playlist_track_not_found")
			}
		}
		added := 0
		for _, id := range p.AddTrackIDs {
			if !set[id] {
				added++
			}
		}
		if added == 0 && len(p.RemoveTrackIDs) == 0 && (p.Name == "" || p.Name == state.Name) {
			return nil, failure(422, "playlist_patch_empty")
		}
		if len(state.Tracks)-len(p.RemoveTrackIDs)+added > 5000 {
			return nil, failure(422, "playlist_track_limit")
		}
		return object{"name": state.Name, "track_count": len(visible), "operation": "patch"}, nil
	}
	return object{"name": state.Name, "track_ids": visible}, nil
}
func agentApplyPlaylist(ctx context.Context, tx pgx.Tx, u user, p agentPlaylistPayload) (string, object, error) {
	ids := p.TrackIDs
	if p.Operation == "patch" {
		ids = append(append([]string{}, p.AddTrackIDs...), p.RemoveTrackIDs...)
	}
	if err := visibleDraftTracks(ctx, tx, u, ids); err != nil {
		return "", nil, err
	}
	playlistID := p.PlaylistID
	name := p.Name
	tracks := []string{}
	snapshot := object{"kind": "playlist"}
	if playlistID == "" {
		var err error
		playlistID, err = agentID()
		if err != nil {
			return "", nil, err
		}
		tracks = append(tracks, p.TrackIDs...)
		_, err = tx.Exec(ctx, `INSERT INTO playlists(id,user_id,name,kind) VALUES($1,$2,$3,'manual')`, playlistID, u.ID, name)
		if err != nil {
			return "", nil, err
		}
		snapshot["action"], snapshot["playlist_id"], snapshot["applied_version"] = "create", playlistID, 1
	} else {
		state, err := agentPlaylist(ctx, tx, u, p, true)
		if err != nil {
			return "", nil, err
		}
		before := []string{}
		visible := map[string]bool{}
		for _, track := range state.Tracks {
			before = append(before, track.ID)
			if track.Visible {
				visible[track.ID] = true
			}
		}
		if p.Operation == "patch" {
			remove := map[string]bool{}
			for _, id := range p.RemoveTrackIDs {
				if !visible[id] {
					return "", nil, failure(404, "playlist_track_not_found")
				}
				remove[id] = true
			}
			kept := map[string]bool{}
			for _, track := range state.Tracks {
				if !remove[track.ID] {
					tracks = append(tracks, track.ID)
					kept[track.ID] = true
				}
			}
			for _, id := range p.AddTrackIDs {
				if !kept[id] {
					tracks = append(tracks, id)
					kept[id] = true
				}
			}
			if p.Name == "" {
				name = state.Name
			}
		} else {
			index := 0
			for _, track := range state.Tracks {
				if !track.Visible {
					tracks = append(tracks, track.ID)
				} else if index < len(p.TrackIDs) {
					tracks = append(tracks, p.TrackIDs[index])
					index++
				}
			}
			tracks = append(tracks, p.TrackIDs[index:]...)
		}
		if len(tracks) > 5000 {
			return "", nil, failure(422, "playlist_track_limit")
		}
		_, err = tx.Exec(ctx, `UPDATE playlists SET name=$2,version=version+1,updated_at=now() WHERE id=$1`, playlistID, name)
		if err != nil {
			return "", nil, err
		}
		_, err = tx.Exec(ctx, `DELETE FROM playlist_tracks WHERE playlist_id=$1`, playlistID)
		if err != nil {
			return "", nil, err
		}
		snapshot["action"], snapshot["playlist_id"], snapshot["before_name"], snapshot["before_track_ids"], snapshot["before_version"], snapshot["applied_version"] = "update", playlistID, state.Name, before, state.Version, state.Version+1
	}
	_, err := tx.Exec(ctx, `INSERT INTO playlist_tracks(playlist_id,track_id,position) SELECT $1,id,ordinality FROM unnest($2::text[]) WITH ORDINALITY tracks(id,ordinality)`, playlistID, tracks)
	if err != nil {
		return "", nil, err
	}
	return playlistID, snapshot, nil
}

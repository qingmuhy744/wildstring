package main

import (
	"context"
	"encoding/json"
	"errors"

	"github.com/jackc/pgx/v5"
)

const albumDraftKind = "album_metadata"

type albumDraftChange struct {
	Album       string `json:"album_id"`
	Version     int    `json:"metadata_version"`
	Description string `json:"description"`
}

type albumDraftState struct {
	albumDraftChange
	Title   string   `json:"album_title"`
	Artists []string `json:"artists"`
	Library string   `json:"library_id"`
	Tracks  []string `json:"-"`
}

func parseAlbumDraft(raw json.RawMessage) (albumDraftChange, error) {
	var payload struct {
		Album       string  `json:"album_id"`
		Version     *int    `json:"metadata_version"`
		Description *string `json:"description"`
	}
	if err := decodeScopedArgs(raw, &payload); err != nil {
		return albumDraftChange{}, err
	}
	if payload.Album == "" || len(payload.Album) > 128 || payload.Version == nil || *payload.Version < 0 || payload.Description == nil {
		return albumDraftChange{}, failure(422, "agent_invalid_input")
	}
	text, err := cleanAlbumDescription(*payload.Description)
	return albumDraftChange{payload.Album, *payload.Version, text}, err
}

// Resolve the display name and artists from the same visible album as the catalog.
func currentDraftAlbum(ctx context.Context, tx pgx.Tx, u user, library, album string) (albumDraftState, error) {
	return readDraftAlbum(ctx, tx, u, library, album, visibleTracks+" AND "+canEditMusic)
}
func readDraftAlbum(ctx context.Context, tx pgx.Tx, u user, library, album, scope string) (albumDraftState, error) {
	var state albumDraftState
	state.Album = album
	err := tx.QueryRow(ctx, `WITH visible AS (`+scope+`), album AS (
 SELECT library_id,min(metadata->>'album') AS title,(array_agg(metadata->'album_artists' ORDER BY id))[1] AS artists,array_agg(id ORDER BY id) AS ids
 FROM visible WHERE metadata->>'status'='available' AND metadata->>'album_id'=$4 GROUP BY library_id)
 SELECT a.library_id,a.title,a.artists,a.ids,coalesce(m.version,0),coalesce(m.description,'') FROM album a
 LEFT JOIN music_album_metadata m ON m.library_id=a.library_id AND m.album_id=$4`, u.ID, u.Profile, library, album).Scan(&state.Library, &state.Title, &state.Artists, &state.Tracks, &state.Version, &state.Description)
	if errors.Is(err, pgx.ErrNoRows) {
		return state, failure(404, "album_not_found")
	}
	return state, err
}

func albumDraftPreview(before albumDraftState, change albumDraftChange) (string, error) {
	if before.Version != change.Version {
		return "", failure(409, "album_metadata_version_conflict")
	}
	if before.Description == change.Description {
		return "", failure(422, "agent_invalid_input")
	}
	return alignmentDigest([]any{before, change}), nil
}

type albumDraftUndo struct {
	Kind    string           `json:"kind"`
	Library string           `json:"library_id"`
	Before  albumDraftChange `json:"before"`
	Tracks  []string         `json:"track_ids"`
}

func revertDraftAlbum(ctx context.Context, tx *eventTx, u user, row agentRevertRow, alias map[string]agentRevertAlias) error {
	var undo albumDraftUndo
	if err := json.Unmarshal(row.Raw, &undo); err != nil {
		return err
	}
	before := undo.Before
	current, err := currentDraftAlbum(ctx, tx, u, undo.Library, before.Album)
	if err != nil {
		return err
	}
	logical := current.Version
	key := "album:" + before.Album
	if previous, ok := alias[key]; ok && previous.physical == current.Version {
		logical = previous.logical
	}
	if logical != before.Version+1 {
		return agentRevertConflict{ObjectID: before.Album, Reason: "version_conflict", Expected: before.Version + 1, Current: &logical}
	}
	if err = saveAlbumDescription(ctx, tx, undo.Library, before.Album, before.Description, &current.Version, u.ID, "agent_revert", row.ID); err != nil {
		return err
	}
	alias[key] = agentRevertAlias{logical: before.Version, physical: current.Version + 1}
	return finishDraftRevert(ctx, tx, u, row, before.Album)
}

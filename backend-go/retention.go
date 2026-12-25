package main

import (
	"net/http"

	"github.com/jackc/pgx/v5"
)

// Both modes use the same per-library retention window. Only an explicit false can delete rows.
func (s *server) cleanupEditHistory(w http.ResponseWriter, r *http.Request, u user) error {
	if err := userOwner(u); err != nil {
		return err
	}
	var body struct {
		Preview *bool `json:"preview"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.Preview == nil {
		return failure(422, "invalid_request")
	}
	ctx := r.Context()
	opts := pgx.TxOptions{IsoLevel: pgx.RepeatableRead}
	if *body.Preview {
		opts.AccessMode = pgx.ReadOnly
	}
	tx, err := s.db.BeginTx(ctx, opts)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	var locked bool
	if err = tx.QueryRow(ctx, `SELECT pg_try_advisory_xact_lock(hashtext('edit_history_cleanup'))`).Scan(&locked); err != nil {
		return err
	}
	if !locked {
		return failure(409, "history_cleanup_busy")
	}
	var total int64
	for _, kind := range []string{"track", "album"} {
		table := kind + "_edit_history"
		expired := `SELECT id FROM (SELECT id,created_at,row_number() OVER(PARTITION BY library_id,action,` + kind + `_id ORDER BY created_at DESC,id DESC) position FROM ` + table + `) ranked WHERE position>20 OR created_at<now()-interval '180 days'`
		if *body.Preview {
			var count int64
			if err = tx.QueryRow(ctx, `SELECT count(*) FROM (`+expired+`) expired`).Scan(&count); err != nil {
				return err
			}
			total += count
		} else {
			deleted, err := tx.Exec(ctx, `DELETE FROM `+table+` WHERE id IN (`+expired+`)`)
			if err != nil {
				return err
			}
			total += deleted.RowsAffected()
		}
	}
	if err = tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, 200, object{"preview": *body.Preview, "counts": object{"edit_history": total}, "artwork_bytes": 0})
	return nil
}

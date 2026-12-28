package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"

	"github.com/jackc/pgx/v5"
)

// The draft rows arrive before compute_jobs. Only attach a preview or undo
// snapshot once the imported job can be tied to the same audio edition.
func (imp *sqliteImporter) migrateBookTranscriptReviews(ctx context.Context, tx pgx.Tx) error {
	if tx == nil {
		return nil
	}
	rows, err := tx.Query(ctx, `SELECT d.id,d.status,d.payload,d.before_values,d.revert_values,d.user_id,u.profile,coalesce(j.book_id,'')
 FROM go_agent_drafts d JOIN users u ON u.id=d.user_id LEFT JOIN compute_jobs j ON j.id=d.payload->>'job_id'
 WHERE d.kind='book_transcript_review' AND d.preview_digest IS NULL AND d.status IN ('pending','approved','applied')`)
	if err != nil {
		return err
	}
	type importedReview struct {
		id, status            string
		payload, before, undo json.RawMessage
		actor                 user
		book                  string
	}
	drafts, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (importedReview, error) {
		var d importedReview
		err := row.Scan(&d.id, &d.status, &d.payload, &d.before, &d.undo, &d.actor.ID, &d.actor.Profile, &d.book)
		return d, err
	})
	if err != nil {
		return err
	}
	skipped := 0
	for _, d := range drafts {
		var change bookTranscriptReview
		var old struct {
			Library string   `json:"library_id"`
			Patches []object `json:"patches"`
		}
		if err = decodeScopedArgs(d.payload, &change); err == nil {
			if json.Unmarshal(d.before, &old) != nil || change.Chapter == nil || d.book == "" || len(old.Patches) != len(change.Patches) || !agentRoleAllows(d.actor, "books:review") {
				err = failure(422, "agent_invalid_input")
			}
		}
		var snapshot *bookReviewUndo
		if err == nil && d.status == "applied" {
			var state bookTranscriptState
			state, err = loadBookTranscript(ctx, tx, d.actor, d.book, *change.Chapter, false)
			if err == nil {
				var original struct {
					bookReviewUndo
					HadPolished *bool `json:"had_polished"`
				}
				if json.Unmarshal(d.undo, &original) != nil || original.Kind != reviewKindBookTranscript || original.Job != change.Job || original.Chapter != *change.Chapter || original.HadPolished == nil ||
					original.Version != change.Version+1 || len(original.Patches) != len(change.Patches) || len(original.Patches) == 0 || state.Job != change.Job || state.Library != old.Library || !state.Polished || state.Version < original.Version {
					err = failure(409, "book_transcript_conflict")
				} else {
					for i, patch := range original.Patches {
						if patch.Index == nil || *patch.Index < 0 || *patch.Index >= len(state.Segments) || change.Patches[i].Index == nil || *patch.Index != *change.Patches[i].Index || patch.Text != old.Patches[i]["text"] {
							err = failure(409, "book_transcript_conflict")
							break
						}
						old.Patches[i] = bookTranscriptExcerpt(*patch.Index, old.Patches[i])
					}
					if !*original.HadPolished {
						original.Patches = nil
					}
					original.Library = old.Library
					snapshot = &original.bookReviewUndo
					var before object
					_ = json.Unmarshal(d.before, &before)
					before["patches"] = old.Patches
					d.before, _ = json.Marshal(before)
				}
			}
		} else if err == nil {
			if change.Reference != "" {
				// Python signed the ebook hash plus cache key. Go uses its
				// managed path. Rebind only a matching prior edition.
				var sha, key, path string
				err = imp.sdb.QueryRowContext(ctx, `SELECT sha256,coalesce(cache_key,'None') FROM book_ebooks WHERE book_id=?`, change.Reference).Scan(&sha, &key)
				if errors.Is(err, sql.ErrNoRows) || err == nil && tokenHash(sha+":"+key) != change.Revision {
					err = failure(409, "reader_edition_changed")
				}
				if err == nil {
					err = tx.QueryRow(ctx, `SELECT path FROM books WHERE id=$1 AND sha256=$2`, change.Reference, sha).Scan(&path)
					if errors.Is(err, pgx.ErrNoRows) {
						err = failure(409, "reader_edition_changed")
					}
					change.Revision = tokenHash(sha + ":" + path)
				}
			}
			if err == nil {
				var before object
				_, before, err = change.check(ctx, tx, d.actor, false)
				if err == nil && before["library_id"] != old.Library {
					err = failure(409, "book_transcript_conflict")
				}
				d.before, _ = json.Marshal(before)
			}
		}
		if err != nil {
			var api apiError
			if !errors.As(err, &api) {
				return err
			}
			// Keep the historical draft and original SQLite source. A stale
			// draft must not advertise an operation we cannot safely perform.
			if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET revert_values=NULL WHERE id=$1`, d.id); err != nil {
				return err
			}
			skipped++
			continue
		}
		digest := alignmentDigest([]any{d.before, change})
		if _, err = tx.Exec(ctx, `UPDATE go_agent_drafts SET before_values=$2,payload=$3,preview_digest=$4,revert_values=$5 WHERE id=$1`, d.id, d.before, change, digest, snapshot); err != nil {
			return err
		}
	}
	if len(drafts) > 0 {
		imp.record("assistant", "book_transcript_review", len(drafts), len(drafts)-skipped, skipped, "skipped reviews require a fresh transcript check")
	}
	return nil
}

package main

import (
	"context"

	"github.com/jackc/pgx/v5"
)

// Import actual visits only. A checkpoint alone cannot establish which
// chapters were read or heard, including after a manual completion.
func (imp *sqliteImporter) migrateBookHistory(ctx context.Context, tx pgx.Tx) error {
	for _, table := range []string{"book_reading_history", "book_listening_history"} {
		ok, err := imp.sqliteHasTable(ctx, table)
		if err != nil {
			return err
		}
		if !ok {
			continue
		}
		source := imp.queryCount(ctx, table)
		reading := table == "book_reading_history"
		query := `SELECT user_id,book_id,sha256,relative_name,start_file_ms,end_file_ms,position_ms,completed,legacy FROM book_listening_history`
		if reading {
			query = `SELECT h.user_id,h.book_id,h.spine_index,h.block_index,h.char_offset,h.fraction,h.completed,h.legacy,
 h.cache_key=coalesce(e.cache_key,''),h.cache_key FROM book_reading_history h LEFT JOIN book_ebooks e USING(book_id)`
		}
		rows, err := imp.sdb.QueryContext(ctx, query)
		if err != nil {
			return err
		}
		defer rows.Close()
		n := 0
		for rows.Next() {
			var user, book string
			var completed, legacy bool
			if reading {
				var spine, block, offset int
				var fraction float64
				var current bool
				var cacheKey string
				if err = rows.Scan(&user, &book, &spine, &block, &offset, &fraction, &completed, &legacy, &current, &cacheKey); err != nil {
					return err
				}
				if !imp.userIDs[user] || !imp.bookIDs[book] {
					continue
				}
				if tx != nil {
					// The active cache key is represented by the imported revision. Keep a
					// superseded key separate so that its positions cannot appear in a new edition.
					_, err = tx.Exec(ctx, `INSERT INTO book_reading_history(book_id,user_id,spine_index,reader_revision,block_index,char_offset,fraction,completed,legacy)
 SELECT id,$2,$3,CASE WHEN $4 THEN reader_revision ELSE $5 END,$6,$7,$8,$9,$10 FROM books WHERE id=$1
 ON CONFLICT(book_id,user_id,spine_index) DO UPDATE SET reader_revision=excluded.reader_revision,block_index=excluded.block_index,
 char_offset=excluded.char_offset,fraction=excluded.fraction,completed=excluded.completed,legacy=excluded.legacy`,
						book, user, spine, current, cacheKey, block, offset, fraction, completed, legacy)
				}
			} else {
				var sha, name string
				var start, end, position int64
				if err = rows.Scan(&user, &book, &sha, &name, &start, &end, &position, &completed, &legacy); err != nil {
					return err
				}
				if !imp.userIDs[user] || !imp.bookIDs[book] {
					continue
				}
				if tx != nil {
					_, err = tx.Exec(ctx, `INSERT INTO book_listening_history(book_id,user_id,sha256,relative_name,start_file_ms,end_file_ms,position_ms,completed,legacy)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(book_id,user_id,sha256,relative_name,start_file_ms,end_file_ms)
 DO UPDATE SET position_ms=excluded.position_ms,completed=excluded.completed,legacy=excluded.legacy`,
						book, user, sha, name, start, end, position, completed, legacy)
				}
			}
			if err != nil {
				return err
			}
			n++
		}
		if err = rows.Err(); err != nil {
			return err
		}
		imp.record("books", table, source, n, source-n, "")
	}
	return nil
}

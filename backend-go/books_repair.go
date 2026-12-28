package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
)

type repairBookAnchor struct{ spine, block, start, length int }

func repairBookAnchors(old, next []bookChapter) (func(int, int, int, bool) (int, int, int, int, error), int) {
	oldStarts := map[[2]int]int{}
	position := 0
	for spine, ch := range old {
		for _, block := range ch.Blocks {
			oldStarts[[2]int{spine, block.BlockIndex}] = position
			position += block.CharLen
		}
	}
	anchors := []repairBookAnchor{}
	total := 0
	for spine, ch := range next {
		for _, block := range ch.Blocks {
			anchors = append(anchors, repairBookAnchor{spine, block.BlockIndex, total, block.CharLen})
			total += block.CharLen
		}
	}
	mapAnchor := func(spine, block, offset int, end bool) (int, int, int, int, error) {
		start, ok := oldStarts[[2]int{spine, block}]
		if !ok || offset < 0 || len(anchors) == 0 {
			return 0, 0, 0, 0, failure(409, "book_repair_anchor_invalid")
		}
		position := min(start+offset, total)
		i := sort.Search(len(anchors), func(i int) bool {
			if end {
				return anchors[i].start >= position
			}
			return anchors[i].start > position
		}) - 1
		if i < 0 {
			i = 0
		}
		a := anchors[i]
		return a.spine, a.block, min(a.length, position-a.start), position, nil
	}
	return mapAnchor, total
}
func repairBookNumber(state object, key string) int {
	value, _ := state[key].(float64)
	return int(value)
}
func (s *server) repairBookContent(r *http.Request, root *os.Root, name, id string) error {
	file, err := root.Open(name)
	if err != nil {
		return err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, 256<<20+1))
	if err != nil {
		return err
	}
	if len(data) > 256<<20 {
		return failure(422, "book_file_too_large")
	}
	var expected string
	if err = s.db.QueryRow(r.Context(), `SELECT sha256 FROM books WHERE id=$1`, id).Scan(&expected); err != nil {
		return err
	}
	hash := sha256.Sum256(data)
	if hex.EncodeToString(hash[:]) != expected {
		return failure(409, "book_repair_source_changed")
	}
	// A verified, unchanged PDF already has stable page indices. Text offsets
	// cannot remap fixed-layout pages because every page has zero characters.
	if strings.EqualFold(filepath.Ext(name), ".pdf") {
		return nil
	}
	var next []bookChapter
	assets := map[string][]byte{}
	if strings.EqualFold(filepath.Ext(name), ".txt") {
		next, err = parseBookTXT(data)
	} else {
		_, _, next, assets, err = parseBookEPUBFull(data)
	}
	if err != nil {
		return err
	}
	tx, err := s.db.Begin(r.Context())
	if err != nil {
		return err
	}
	defer tx.Rollback(r.Context())
	var old []bookChapter
	var currentHash string
	if err = tx.QueryRow(r.Context(), `SELECT chapters,sha256 FROM books WHERE id=$1 FOR UPDATE`, id).Scan(&old, &currentHash); err != nil {
		return err
	}
	if currentHash != expected {
		return failure(409, "book_repair_source_changed")
	}
	previous, _ := json.Marshal(old)
	updated, _ := json.Marshal(next)
	changed := !bytes.Equal(previous, updated)
	mapper, total := repairBookAnchors(old, next)
	if changed {
		type progress struct {
			user    string
			state   object
			version int
		}
		rows, e := tx.Query(r.Context(), `SELECT user_id,state,version FROM book_reading_progress WHERE book_id=$1`, id)
		if e != nil {
			return e
		}
		values := []progress{}
		for rows.Next() {
			var v progress
			if e = rows.Scan(&v.user, &v.state, &v.version); e != nil {
				rows.Close()
				return e
			}
			values = append(values, v)
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		for _, v := range values {
			spine, block, offset, pos, e := mapper(repairBookNumber(v.state, "spine_index"), repairBookNumber(v.state, "block_index"), repairBookNumber(v.state, "char_offset"), false)
			if e != nil {
				return e
			}
			v.state["spine_index"] = spine
			v.state["block_index"] = block
			v.state["char_offset"] = offset
			v.state["chapter_title"] = next[spine].Title
			ratio := 0.0
			if total > 0 {
				ratio = float64(pos) / float64(total)
			}
			v.state["overall_ratio"] = ratio
			v.state["version"] = v.version + 1
			v.state["session_id"] = ""
			v.state["device_id"] = ""
			v.state["sequence"] = 0
			if _, e = tx.Exec(r.Context(), `UPDATE book_reading_progress SET state=$3,version=version+1,session_id='',device_id='',sequence=0 WHERE book_id=$1 AND user_id=$2`, id, v.user, v.state); e != nil {
				return e
			}
		}
		type item struct {
			id, kind string
			state    object
		}
		itemRows, e := tx.Query(r.Context(), `SELECT id,kind,state FROM book_personal_items WHERE book_id=$1 AND (kind='annotations' OR (kind='bookmarks' AND state->>'kind'='ebook'))`, id)
		if e != nil {
			return e
		}
		items := []item{}
		for itemRows.Next() {
			var v item
			if e = itemRows.Scan(&v.id, &v.kind, &v.state); e != nil {
				itemRows.Close()
				return e
			}
			items = append(items, v)
		}
		e = itemRows.Err()
		itemRows.Close()
		if e != nil {
			return e
		}
		for _, v := range items {
			spine := repairBookNumber(v.state, "spine_index")
			if v.kind == "bookmarks" {
				newSpine, newBlock, newOffset, _, e := mapper(spine, repairBookNumber(v.state, "block_index"), repairBookNumber(v.state, "char_offset"), false)
				if e != nil {
					return e
				}
				v.state["spine_index"] = newSpine
				v.state["block_index"] = newBlock
				v.state["char_offset"] = newOffset
			} else {
				newSpine, startBlock, startOffset, _, e := mapper(spine, repairBookNumber(v.state, "start_block_index"), repairBookNumber(v.state, "start_char_offset"), false)
				if e != nil {
					return e
				}
				endOffset := repairBookNumber(v.state, "end_char_offset")
				endSpine, endBlock, endOffset, _, e := mapper(spine, repairBookNumber(v.state, "end_block_index"), endOffset, endOffset > 0)
				if e != nil {
					return e
				}
				if endSpine != newSpine {
					return failure(409, "book_repair_annotation_spans_chapters")
				}
				v.state["spine_index"] = newSpine
				v.state["start_block_index"] = startBlock
				v.state["start_char_offset"] = startOffset
				v.state["end_block_index"] = endBlock
				v.state["end_char_offset"] = endOffset
			}
			if _, e = tx.Exec(r.Context(), `UPDATE book_personal_items SET state=$2 WHERE id=$1`, v.id, v.state); e != nil {
				return e
			}
		}
	}
	if _, err = tx.Exec(r.Context(), `UPDATE books SET chapters=$2,total_chars=$3,reader_revision=CASE WHEN $4 THEN gen_random_uuid()::text ELSE reader_revision END WHERE id=$1`, id, next, total, changed); err != nil {
		return err
	}
	if _, err = tx.Exec(r.Context(), `DELETE FROM book_ebook_assets WHERE book_id=$1`, id); err != nil {
		return err
	}
	if err = storeBookAssets(r.Context(), tx, id, assets); err != nil {
		return err
	}
	return tx.Commit(r.Context())
}

func (s *server) validateBookRepairSource(r *http.Request, id string) error {
	var rootPath, path, expected string
	err := s.db.QueryRow(r.Context(), `SELECT s.root,e.source_path,b.sha256 FROM book_ebook_sources e JOIN book_sources s ON s.id=e.source_id JOIN books b ON b.id=e.book_id WHERE e.book_id=$1`, id).Scan(&rootPath, &path, &expected)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return failure(409, "book_repair_source_changed")
	}
	defer root.Close()
	file, err := root.Open(path)
	if err != nil {
		return failure(409, "book_repair_source_changed")
	}
	defer file.Close()
	hash := sha256.New()
	n, err := io.Copy(hash, io.LimitReader(file, 256<<20+1))
	if err != nil || n > 256<<20 || hex.EncodeToString(hash.Sum(nil)) != expected {
		return failure(409, "book_repair_source_changed")
	}
	return nil
}

package main

import (
	"bytes"
	"compress/gzip"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
)

const (
	maxInkCompressedBytes   = 64 * 1024
	maxInkDecompressedBytes = 256 * 1024
	maxInkPointsPerStroke   = 4096
	inkMinX                 = -80.0
	inkMaxX                 = 880.0
	inkMinY                 = -80.0
	inkMaxY                 = 8800.0
)

func inkReadVarint(data []byte, pos int) (uint64, int, error) {
	var result uint64
	var shift uint
	for {
		if pos >= len(data) || shift >= 70 {
			return 0, pos, errors.New("truncated or overflowed protobuf varint")
		}
		b := data[pos]
		pos++
		result |= uint64(b&0x7f) << shift
		if b&0x80 == 0 {
			return result, pos, nil
		}
		shift += 7
	}
}

func inkZigzagDecode(v uint64) int64 {
	return int64((v >> 1) ^ uint64(-int64(v&1)))
}

func inkZigzagEncode(v int64) uint64 {
	if v < 0 {
		return uint64((v << 1) ^ (v >> 63))
	}
	return uint64(v << 1)
}

func inkAppendVarint(dst []byte, v uint64) []byte {
	for v > 0x7f {
		dst = append(dst, byte((v&0x7f)|0x80))
		v >>= 7
	}
	return append(dst, byte(v))
}

func inkSkipField(data []byte, pos int, wireType uint64) (int, error) {
	switch wireType {
	case 0:
		_, next, err := inkReadVarint(data, pos)
		return next, err
	case 1:
		pos += 8
	case 2:
		l, next, err := inkReadVarint(data, pos)
		if err != nil {
			return pos, err
		}
		if l > uint64(len(data)-next) {
			return pos, errors.New("truncated protobuf field")
		}
		pos = next + int(l)
	case 5:
		pos += 4
	default:
		return pos, fmt.Errorf("unsupported protobuf wire type: %d", wireType)
	}
	if pos > len(data) {
		return pos, errors.New("truncated protobuf field")
	}
	return pos, nil
}

func inkDecodeNumericRun(data []byte) ([]float64, error) {
	pos := 0
	end := len(data)
	var deltas []int64
	scale := 1.0
	offset := 0.0
	for pos < end {
		tag, next, err := inkReadVarint(data, pos)
		if err != nil {
			return nil, err
		}
		pos = next
		fieldNum := tag >> 3
		wireType := tag & 0x07
		switch {
		case fieldNum == 1 && wireType == 2:
			l, n2, err := inkReadVarint(data, pos)
			if err != nil {
				return nil, err
			}
			pos = n2
			if l > uint64(end-pos) {
				return nil, errors.New("truncated packed deltas")
			}
			subEnd := pos + int(l)
			for pos < subEnd {
				raw, n3, err := inkReadVarint(data, pos)
				if err != nil {
					return nil, err
				}
				pos = n3
				deltas = append(deltas, inkZigzagDecode(raw))
				if len(deltas) > maxInkPointsPerStroke {
					return nil, errors.New("too many points in stroke")
				}
			}
		case fieldNum == 1 && wireType == 0:
			raw, n2, err := inkReadVarint(data, pos)
			if err != nil {
				return nil, err
			}
			pos = n2
			deltas = append(deltas, inkZigzagDecode(raw))
			if len(deltas) > maxInkPointsPerStroke {
				return nil, errors.New("too many points in stroke")
			}
		case fieldNum == 2 && wireType == 5:
			if pos+4 > end {
				return nil, errors.New("truncated float scale")
			}
			scale = float64(math.Float32frombits(binary.LittleEndian.Uint32(data[pos : pos+4])))
			pos += 4
		case fieldNum == 3 && wireType == 5:
			if pos+4 > end {
				return nil, errors.New("truncated float offset")
			}
			offset = float64(math.Float32frombits(binary.LittleEndian.Uint32(data[pos : pos+4])))
			pos += 4
		default:
			pos, err = inkSkipField(data, pos, wireType)
			if err != nil {
				return nil, err
			}
		}
	}
	if math.IsNaN(scale) || math.IsInf(scale, 0) || math.IsNaN(offset) || math.IsInf(offset, 0) {
		return nil, errors.New("non-finite numeric run parameters")
	}
	values := make([]float64, len(deltas))
	var acc int64
	for i, d := range deltas {
		acc += d
		v := offset + scale*float64(acc)
		if math.IsNaN(v) || math.IsInf(v, 0) {
			return nil, errors.New("non-finite decoded coordinate")
		}
		values[i] = v
	}
	return values, nil
}

func inkDecompress(raw []byte) ([]byte, error) {
	if len(raw) >= 2 && raw[0] == 0x1f && raw[1] == 0x8b {
		gr, err := gzip.NewReader(bytes.NewReader(raw))
		if err != nil {
			return nil, errors.New("invalid gzip stroke payload")
		}
		defer gr.Close()
		limited := io.LimitReader(gr, maxInkDecompressedBytes+1)
		out, err := io.ReadAll(limited)
		if err != nil {
			return nil, errors.New("invalid gzip stroke payload")
		}
		if len(out) > maxInkDecompressedBytes {
			return nil, errors.New("decompressed stroke payload exceeds limit")
		}
		return out, nil
	}
	if len(raw) > maxInkDecompressedBytes {
		return nil, errors.New("stroke payload exceeds limit")
	}
	return raw, nil
}

// decodeInkInputBatch decodes a base64 Google Ink CodedStrokeInputBatch into (x, y, pressure) tuples.
func decodeInkInputBatch(inputsB64 string) ([][3]float64, error) {
	if inputsB64 == "" || len(inputsB64) > (maxInkCompressedBytes*4)/3+16 {
		return nil, errors.New("invalid encoded stroke size")
	}
	raw, err := base64.StdEncoding.DecodeString(inputsB64)
	if err != nil {
		return nil, errors.New("invalid base64 stroke payload")
	}
	if len(raw) == 0 || len(raw) > maxInkCompressedBytes {
		return nil, errors.New("compressed stroke payload exceeds limit")
	}
	data, err := inkDecompress(raw)
	if err != nil {
		return nil, err
	}
	var xs, ys, elapsed, pressures []float64
	pos := 0
	end := len(data)
	for pos < end {
		tag, next, err := inkReadVarint(data, pos)
		if err != nil {
			return nil, err
		}
		pos = next
		fieldNum := tag >> 3
		wireType := tag & 0x07
		if wireType == 2 && (fieldNum == 1 || fieldNum == 2 || fieldNum == 3 || fieldNum == 4 || fieldNum == 5 || fieldNum == 6 || fieldNum == 11) {
			l, n2, err := inkReadVarint(data, pos)
			if err != nil {
				return nil, err
			}
			pos = n2
			if l > uint64(end-pos) {
				return nil, errors.New("truncated nested numeric run")
			}
			chunk := data[pos : pos+int(l)]
			pos += int(l)
			switch fieldNum {
			case 1:
				xs, err = inkDecodeNumericRun(chunk)
			case 2:
				ys, err = inkDecodeNumericRun(chunk)
			case 3:
				elapsed, err = inkDecodeNumericRun(chunk)
			case 4:
				pressures, err = inkDecodeNumericRun(chunk)
			}
			if err != nil {
				return nil, err
			}
		} else {
			pos, err = inkSkipField(data, pos, wireType)
			if err != nil {
				return nil, err
			}
		}
	}
	if len(xs) == 0 || len(ys) == 0 {
		return nil, errors.New("stroke is missing x/y coordinates")
	}
	count := len(xs)
	if count != len(ys) || count > maxInkPointsPerStroke {
		return nil, errors.New("mismatched or excessive stroke point count")
	}
	if elapsed != nil && len(elapsed) != count {
		return nil, errors.New("mismatched elapsed time count")
	}
	if pressures != nil && len(pressures) != count {
		return nil, errors.New("mismatched pressure count")
	}
	roundTo := func(v float64, scale float64) float64 {
		return math.Round(v*scale) / scale
	}
	pts := make([][3]float64, count)
	for i := 0; i < count; i++ {
		x, y := xs[i], ys[i]
		if x < inkMinX || x > inkMaxX || y < inkMinY || y > inkMaxY {
			return nil, fmt.Errorf("stroke coordinate out of page bounds: (%v, %v)", x, y)
		}
		p := 0.5
		if pressures != nil && math.Abs(pressures[i]+1.0) > 0.01 {
			pr := pressures[i]
			if pr >= 0.0 && pr <= 1.0 {
				p = pr
			} else if pr >= -0.005 && pr <= 1.005 {
				p = math.Max(0.0, math.Min(1.0, pr))
			} else {
				return nil, fmt.Errorf("stroke pressure out of bounds: %v", pr)
			}
		}
		pts[i] = [3]float64{roundTo(x, 1000), roundTo(y, 1000), roundTo(p, 10000)}
	}
	return pts, nil
}

// encodeInkInputBatch encodes (x, y, pressure) tuples into base64 Google Ink CodedStrokeInputBatch (for tests).
func encodeInkInputBatch(points [][3]float64) string {
	encodeRun := func(fieldNum uint64, vals []float64, scale float32) []byte {
		var packed []byte
		var prev int64
		for _, v := range vals {
			cur := int64(math.Round(v / float64(scale)))
			packed = inkAppendVarint(packed, inkZigzagEncode(cur-prev))
			prev = cur
		}
		var run []byte
		run = inkAppendVarint(run, (1<<3)|2)
		run = inkAppendVarint(run, uint64(len(packed)))
		run = append(run, packed...)
		var sbuf [4]byte
		binary.LittleEndian.PutUint32(sbuf[:], math.Float32bits(scale))
		run = inkAppendVarint(run, (2<<3)|5)
		run = append(run, sbuf[:]...)
		var out []byte
		out = inkAppendVarint(out, (fieldNum<<3)|2)
		out = inkAppendVarint(out, uint64(len(run)))
		out = append(out, run...)
		return out
	}
	xs := make([]float64, len(points))
	ys := make([]float64, len(points))
	ps := make([]float64, len(points))
	for i, pt := range points {
		xs[i], ys[i], ps[i] = pt[0], pt[1], pt[2]
	}
	var payload []byte
	payload = append(payload, encodeRun(1, xs, 0.01)...)
	payload = append(payload, encodeRun(2, ys, 0.01)...)
	payload = append(payload, encodeRun(4, ps, 0.001)...)
	return base64.StdEncoding.EncodeToString(payload)
}

func serializeInkNote(page, inkVersion int, language, recognized string, manual *string, bboxesRaw []byte, updatedAt float64) object {
	effective := recognized
	edited := false
	if manual != nil {
		effective = *manual
		edited = true
	}
	var bboxesVal any
	if len(bboxesRaw) > 0 && string(bboxesRaw) != "null" {
		bboxesVal = json.RawMessage(bboxesRaw)
	}
	return object{
		"page":            page,
		"language":        language,
		"ink_version":     inkVersion,
		"recognized_text": recognized,
		"manual_text":     manual,
		"effective_text":  effective,
		"edited":          edited,
		"bboxes":          bboxesVal,
		"updated_at":      updatedAt,
	}
}

func (s *server) bookPDFInkPages(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT page, version, jsonb_array_length(strokes_json) AS count
		FROM book_pdf_ink
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND strokes_json != '[]'::jsonb
		ORDER BY page`, bookID, u.ID, sha)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var page, version, count int
		if err := rows.Scan(&page, &version, &count); err != nil {
			return err
		}
		items = append(items, object{"page": page, "version": version, "count": count})
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, items)
	return nil
}

func (s *server) bookPDFInkNotes(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	rows, err := s.db.Query(r.Context(), `SELECT n.page, n.language, n.ink_version, n.recognized_text,
			n.manual_text, n.bboxes_json, n.updated_at
		FROM book_pdf_ink_notes n
		JOIN book_pdf_ink i ON i.book_id=n.book_id AND i.user_id=n.user_id
			AND i.sha256=n.sha256 AND i.page=n.page AND i.strokes_json != '[]'::jsonb
		WHERE n.book_id=$1 AND n.user_id=$2 AND n.sha256=$3
		ORDER BY n.page`, bookID, u.ID, sha)
	if err != nil {
		return err
	}
	defer rows.Close()
	items := []object{}
	for rows.Next() {
		var page, inkVersion int
		var lang, recognized string
		var manual *string
		var bboxesRaw []byte
		var updatedAt float64
		if err := rows.Scan(&page, &lang, &inkVersion, &recognized, &manual, &bboxesRaw, &updatedAt); err != nil {
			return err
		}
		items = append(items, serializeInkNote(page, inkVersion, lang, recognized, manual, bboxesRaw, updatedAt))
	}
	if err := rows.Err(); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, object{"items": items})
	return nil
}

func (s *server) bookPDFPutInkNote(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	var body struct {
		InkVersion  int          `json:"ink_version"`
		Language    string       `json:"language"`
		Mode        string       `json:"mode"`
		Text        string       `json:"text"`
		ClearManual bool         `json:"clear_manual"`
		BBoxes      [][4]float64 `json:"bboxes"`
	}
	if err := readJSON(w, r, &body); err != nil {
		return err
	}
	if body.InkVersion < 1 {
		return failure(http.StatusUnprocessableEntity, "ink_note_version_invalid")
	}
	if body.Language == "" {
		body.Language = "zh-Hans"
	}
	if body.Language != "zh-Hans" && body.Language != "en-US" {
		return failure(http.StatusUnprocessableEntity, "invalid_language")
	}
	if body.Mode != "auto" && body.Mode != "manual" {
		return failure(http.StatusUnprocessableEntity, "invalid_mode")
	}
	if len([]rune(body.Text)) > 16000 {
		return failure(http.StatusUnprocessableEntity, "text_too_long")
	}
	if len(body.BBoxes) > 256 {
		return failure(http.StatusUnprocessableEntity, "too_many_bboxes")
	}
	for _, box := range body.BBoxes {
		for _, v := range box {
			if math.IsNaN(v) || math.IsInf(v, 0) || v < 0 || v > 1 {
				return failure(http.StatusUnprocessableEntity, "invalid_bbox")
			}
		}
	}
	var bboxesJSON []byte
	if body.BBoxes != nil {
		bboxesJSON, err = json.Marshal(body.BBoxes)
		if err != nil {
			return err
		}
	}

	now := float64(time.Now().UnixNano()) / 1e9
	ctx := r.Context()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)

	var inkVersion int
	var strokesRaw []byte
	err = tx.QueryRow(ctx, `SELECT version, strokes_json FROM book_pdf_ink
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4 FOR UPDATE`,
		bookID, u.ID, sha, page).Scan(&inkVersion, &strokesRaw)
	if errors.Is(err, pgx.ErrNoRows) || string(bytes.TrimSpace(strokesRaw)) == "[]" {
		return failure(http.StatusNotFound, "book_pdf_ink_not_found")
	}
	if err != nil {
		return err
	}
	if body.InkVersion > inkVersion {
		return failure(http.StatusUnprocessableEntity, "ink_note_version_invalid")
	}

	var existingInkVer int
	hasExisting := true
	err = tx.QueryRow(ctx, `SELECT ink_version FROM book_pdf_ink_notes
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4 FOR UPDATE`,
		bookID, u.ID, sha, page).Scan(&existingInkVer)
	if errors.Is(err, pgx.ErrNoRows) {
		hasExisting = false
	} else if err != nil {
		return err
	}

	if body.Mode == "auto" {
		var ns noteSettings
		ns, err = loadNoteSettings(ctx, tx, u.ID)
		if err != nil {
			return err
		}
		if !ns.SyncRecognizedNotes {
			return failure(http.StatusForbidden, "ink_note_sync_disabled")
		}
		if hasExisting && existingInkVer > body.InkVersion {
			return failure(http.StatusConflict, "ink_note_stale_version")
		}
		if !hasExisting {
			_, err = tx.Exec(ctx, `INSERT INTO book_pdf_ink_notes
				(book_id, user_id, sha256, page, language, ink_version, recognized_text, manual_text, bboxes_json, updated_at)
				VALUES ($1,$2,$3,$4,$5,$6,$7,NULL,$8,$9)`,
				bookID, u.ID, sha, page, body.Language, body.InkVersion, body.Text, nullableJSONB(bboxesJSON), now)
		} else {
			_, err = tx.Exec(ctx, `UPDATE book_pdf_ink_notes
				SET language=$5, ink_version=$6, recognized_text=$7,
					bboxes_json=COALESCE($8, bboxes_json), updated_at=$9
				WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
				bookID, u.ID, sha, page, body.Language, body.InkVersion, body.Text, nullableJSONB(bboxesJSON), now)
		}
	} else {
		var manualVal *string
		if !body.ClearManual {
			v := body.Text
			manualVal = &v
		}
		if !hasExisting {
			_, err = tx.Exec(ctx, `INSERT INTO book_pdf_ink_notes
				(book_id, user_id, sha256, page, language, ink_version, recognized_text, manual_text, bboxes_json, updated_at)
				VALUES ($1,$2,$3,$4,$5,$6,'',$7,$8,$9)`,
				bookID, u.ID, sha, page, body.Language, body.InkVersion, manualVal, nullableJSONB(bboxesJSON), now)
		} else {
			_, err = tx.Exec(ctx, `UPDATE book_pdf_ink_notes
				SET manual_text=$5, language=$6, ink_version=GREATEST(ink_version, $7),
					bboxes_json=COALESCE($8, bboxes_json), updated_at=$9
				WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
				bookID, u.ID, sha, page, manualVal, body.Language, body.InkVersion, nullableJSONB(bboxesJSON), now)
		}
	}
	if err != nil {
		return err
	}

	var outPage, outInkVer int
	var outLang, outRec string
	var outManual *string
	var outBBoxes []byte
	var outUpdated float64
	if err := tx.QueryRow(ctx, `SELECT page, language, ink_version, recognized_text, manual_text, bboxes_json, updated_at
		FROM book_pdf_ink_notes WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
		bookID, u.ID, sha, page).Scan(&outPage, &outLang, &outInkVer, &outRec, &outManual, &outBBoxes, &outUpdated); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, serializeInkNote(outPage, outInkVer, outLang, outRec, outManual, outBBoxes, outUpdated))
	return nil
}

func nullableJSONB(b []byte) any {
	if len(b) == 0 {
		return nil
	}
	return string(b)
}

func (s *server) bookPDFDeleteInkNote(w http.ResponseWriter, r *http.Request, u user) error {
	bookID, sha, _, err := s.resolvePDFDocument(r, u)
	if err != nil {
		return err
	}
	page, err := strconv.Atoi(r.PathValue("page"))
	if err != nil || page < 0 || page > 5000 {
		return failure(http.StatusNotFound, "book_chapter_not_found")
	}
	if _, err := s.db.Exec(r.Context(), `DELETE FROM book_pdf_ink_notes
		WHERE book_id=$1 AND user_id=$2 AND sha256=$3 AND page=$4`,
		bookID, u.ID, sha, page); err != nil {
		return err
	}
	w.WriteHeader(http.StatusNoContent)
	return nil
}

package main

import (
	"fmt"
	"strings"
	"unicode"

	"github.com/mozillazg/go-pinyin"
	"golang.org/x/text/unicode/norm"
)

// browseKeys matches Python's exact 28 buckets.
// Note: "0–9" uses U+2013 EN DASH, NOT ASCII hyphen-minus.
var browseKeys = []string{
	"0–9",
	"A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
	"N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z",
	"#",
}

// Common Chinese polyphone phrase overrides to match pypinyin phrase output.
var pinyinPhraseOverrides = []struct {
	phrase string
	roman  string
}{
	{"重庆", "chongqing"},
	{"长春", "changchun"},
	{"银行", "yinhang"},
	{"快乐", "kuaile"},
	{"音乐", "yinyue"},
	{"乐人", "leren"},
	{"重金属", "zhongjinshu"},
	{"重磅", "zhongbang"},
	{"重新", "chongxin"},
	{"重复", "chongfu"},
	{"重要", "zhongyao"},
	{"长度", "changdu"},
	{"成长", "chengzhang"},
	{"行长", "hangzhang"},
	{"行走", "xingzou"},
}

var defaultPinyinArgs = func() pinyin.Args {
	args := pinyin.NewArgs()
	args.Style = pinyin.Normal
	args.Heteronym = false
	args.Fallback = func(r rune, _ pinyin.Args) []string {
		return nil
	}
	return args
}()

func stripCombiningMarks(s string) string {
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range norm.NFD.String(s) {
		if unicode.Is(unicode.Mn, r) {
			continue
		}
		b.WriteRune(r)
	}
	return b.String()
}

func transliterateToSortKey(value string) string {
	trimmed := strings.TrimSpace(value)
	if trimmed == "" {
		return ""
	}
	hasNonASCII := false
	for i := 0; i < len(trimmed); i++ {
		if trimmed[i] >= 0x80 {
			hasNonASCII = true
			break
		}
	}
	if !hasNonASCII {
		return strings.ToLower(trimmed)
	}
	lower := strings.ToLower(norm.NFKC.String(trimmed))

	// Apply phrase overrides first by replacing matched phrases with their
	// romanized form wrapped so subsequent rune-by-rune conversion leaves them intact.
	replaced := lower
	for _, ov := range pinyinPhraseOverrides {
		if strings.Contains(replaced, ov.phrase) {
			replaced = strings.ReplaceAll(replaced, ov.phrase, ov.roman)
		}
	}

	var out strings.Builder
	out.Grow(len(replaced))
	for _, r := range replaced {
		if unicode.Is(unicode.Han, r) {
			if py := pinyin.SinglePinyin(r, defaultPinyinArgs); len(py) > 0 && py[0] != "" {
				out.WriteString(strings.ToLower(py[0]))
				continue
			}
		}
		out.WriteRune(r)
	}
	return stripCombiningMarks(out.String())
}

// nameOrder returns the (browse_key, sort_key) pair matching Python's name_order().
func nameOrder(value string) (string, string) {
	trimmed := strings.Join(strings.Fields(value), " ")
	if trimmed == "" {
		return "#", "27::"
	}
	lower := strings.ToLower(norm.NFKC.String(trimmed))
	key := transliterateToSortKey(trimmed)
	bucket := "#"
	bucketIdx := 27
	if key != "" {
		for _, r := range key {
			switch {
			case r >= '0' && r <= '9':
				bucket = "0–9"
				bucketIdx = 0
			case r >= 'a' && r <= 'z':
				bucketIdx = int(r-'a') + 1
				bucket = browseKeys[bucketIdx]
			}
			break
		}
	}
	return bucket, fmt.Sprintf("%02d:%s:%s", bucketIdx, key, lower)
}

func browseSortKey(value string) string {
	_, sortKey := nameOrder(value)
	return sortKey
}

func browseBucketIndex(sortKey string) int {
	if len(sortKey) >= 3 && sortKey[2] == ':' {
		d0, d1 := sortKey[0], sortKey[1]
		if d0 >= '0' && d0 <= '9' && d1 >= '0' && d1 <= '9' {
			idx := int(d0-'0')*10 + int(d1-'0')
			if idx >= 0 && idx < len(browseKeys) {
				return idx
			}
		}
	}
	for _, ch := range sortKey {
		ch = unicode.ToUpper(ch)
		switch {
		case ch >= '0' && ch <= '9':
			return 0
		case ch >= 'A' && ch <= 'Z':
			return int(ch-'A') + 1
		}
		break
	}
	return 27
}

type browseGroup struct {
	Key    string `json:"key"`
	Offset *int   `json:"offset"`
	Count  int    `json:"count"`
}

func (g *browseGroup) add(position int) {
	if g.Offset == nil {
		g.Offset = &position
	}
	g.Count++
}

// Book rails use A–Z then #, with no separate numeric group.
func bookTitleOrder(title string) (int, string) {
	key := transliterateToSortKey(strings.TrimLeftFunc(title, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsPunct(r)
	}))
	if len(key) > 0 && key[0] >= 'a' && key[0] <= 'z' {
		return int(key[0] - 'a'), key
	}
	return 26, key
}

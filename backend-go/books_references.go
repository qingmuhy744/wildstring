package main

import (
	"math"
	"sort"
	"strings"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

type transcriptSegment struct {
	Start float64 `json:"start"`
	End   float64 `json:"end"`
	Text  string  `json:"text"`
}

type refChapter struct {
	Spine  int
	Blocks []refBlock
}

type refBlock struct {
	BlockIndex int
	Text       string
}

type refAnchor struct {
	Segment int `json:"segment"`
	Spine   int `json:"spine"`
	Block   int `json:"block"`
}

type refParagraphAnchor struct {
	BlockIndex   int   `json:"block_index"`
	SegmentIndex int   `json:"segment_index"`
	StartMS      int64 `json:"start_ms"`
	EndMS        int64 `json:"end_ms"`
}

type refLocateResult struct {
	Status  string      `json:"status"`
	Sampled int         `json:"sampled"`
	Hits    int         `json:"hits"`
	Range   *[2]int     `json:"range"`
	Anchors []refAnchor `json:"anchors"`
}

// normalizeRefText applies NFKC, lowercase/casefold, and removes non-word characters and underscores.
func normalizeRefText(text string) string {
	nfkc := norm.NFKC.String(text)
	var b strings.Builder
	b.Grow(len(nfkc))
	for _, r := range nfkc {
		if unicode.IsLetter(r) || unicode.IsNumber(r) {
			b.WriteRune(unicode.ToLower(r))
		}
	}
	return b.String()
}

func runeNGrams(runes []rune, width int) map[string]struct{} {
	if len(runes) < width {
		return nil
	}
	out := make(map[string]struct{}, len(runes)-width+1)
	for i := 0; i <= len(runes)-width; i++ {
		out[string(runes[i:i+width])] = struct{}{}
	}
	return out
}

func medianInt(vals []int) int {
	cp := make([]int, len(vals))
	copy(cp, vals)
	sort.Ints(cp)
	return cp[len(cp)/2]
}

type refCandidate struct {
	segIndex int
	spine    int
	block    int
	pos      int
}

func refKeyLess(a, b refCandidate) bool {
	if a.spine != b.spine {
		return a.spine < b.spine
	}
	if a.block != b.block {
		return a.block < b.block
	}
	return a.pos < b.pos
}

func lisCandidates(items []refCandidate) []int {
	if len(items) == 0 {
		return nil
	}
	tails := make([]refCandidate, 0, len(items))
	ends := make([]int, 0, len(items))
	links := make([]int, len(items))
	for pos, item := range items {
		i := sort.Search(len(tails), func(j int) bool {
			return !refKeyLess(tails[j], item)
		})
		if i > 0 {
			links[pos] = ends[i-1]
		} else {
			links[pos] = -1
		}
		if i == len(tails) {
			tails = append(tails, item)
			ends = append(ends, pos)
		} else {
			tails[i] = item
			ends[i] = pos
		}
	}
	var selected []int
	for cursor := ends[len(ends)-1]; cursor != -1; cursor = links[cursor] {
		selected = append(selected, cursor)
	}
	for l, r := 0, len(selected)-1; l < r; l, r = l+1, r-1 {
		selected[l], selected[r] = selected[r], selected[l]
	}
	return selected
}

func formatRefMatches(matches []refAnchor, sampled int) refLocateResult {
	step := (len(matches) + 29) / 30
	if step < 1 {
		step = 1
	}
	anchors := make([]refAnchor, 0, (len(matches)+step-1)/step)
	for i := 0; i < len(matches); i += step {
		anchors = append(anchors, matches[i])
	}
	rng := [2]int{matches[0].Spine, matches[len(matches)-1].Spine}
	return refLocateResult{
		Status:  "matched",
		Sampled: sampled,
		Hits:    len(matches),
		Range:   &rng,
		Anchors: anchors,
	}
}

type spineBlockKey struct {
	spine int
	block int
}

type sbLoc struct {
	spine int
	block int
	pos   int
}

type normSeg struct {
	index int
	runes []rune
}

type normChapter struct {
	spine  int
	blocks []struct {
		blockIndex int
		runes      []rune
	}
}

func refStage1Exact(segNorm []normSeg, chapters []normChapter) ([]refAnchor, int) {
	const width = 8
	samples := make(map[int]map[string]struct{})
	wanted := make(map[string]struct{})
	for _, seg := range segNorm {
		last := len(seg.runes) - width
		if last < 0 {
			continue
		}
		var offsets []int
		for j := 0; j < last; j += 4 {
			offsets = append(offsets, j)
		}
		if len(offsets) == 0 || offsets[len(offsets)-1] != last {
			offsets = append(offsets, last)
		}
		if len(offsets) > 12 {
			step := len(offsets) / 12
			if step < 1 {
				step = 1
			}
			var slim []int
			for i := 0; i < len(offsets) && len(slim) < 11; i += step {
				slim = append(slim, offsets[i])
			}
			offsets = append(slim, last)
		}
		s := make(map[string]struct{}, len(offsets))
		for _, off := range offsets {
			key := string(seg.runes[off : off+width])
			s[key] = struct{}{}
			wanted[key] = struct{}{}
		}
		samples[seg.index] = s
	}
	if len(samples) == 0 {
		return nil, 0
	}
	found := make(map[string]*sbLoc)
	ambiguous := make(map[string]bool)
	for _, ch := range chapters {
		for _, blk := range ch.blocks {
			limit := len(blk.runes) - width + 1
			for j := 0; j < limit; j++ {
				key := string(blk.runes[j : j+width])
				if _, ok := wanted[key]; !ok {
					continue
				}
				if ambiguous[key] {
					continue
				}
				if _, exists := found[key]; exists {
					delete(found, key)
					ambiguous[key] = true
				} else {
					found[key] = &sbLoc{spine: ch.spine, block: blk.blockIndex, pos: j}
				}
			}
		}
	}
	var candidates []refCandidate
	for _, seg := range segNorm {
		phrases, ok := samples[seg.index]
		if !ok {
			continue
		}
		counts := make(map[spineBlockKey]int)
		earliest := make(map[spineBlockKey]int)
		totalHits := 0
		for key := range phrases {
			loc := found[key]
			if loc == nil {
				continue
			}
			sb := spineBlockKey{spine: loc.spine, block: loc.block}
			counts[sb]++
			totalHits++
			if prev, exists := earliest[sb]; !exists || loc.pos < prev {
				earliest[sb] = loc.pos
			}
		}
		if len(counts) == 0 {
			continue
		}
		var bestSB spineBlockKey
		bestN := -1
		for sb, n := range counts {
			if n > bestN {
				bestN = n
				bestSB = sb
			}
		}
		if len(counts) == 1 || (bestN >= 2 && bestN*2 > totalHits) {
			candidates = append(candidates, refCandidate{
				segIndex: seg.index,
				spine:    bestSB.spine,
				block:    bestSB.block,
				pos:      earliest[bestSB],
			})
		}
	}
	order := lisCandidates(candidates)
	matches := make([]refAnchor, 0, len(order))
	for _, pos := range order {
		c := candidates[pos]
		matches = append(matches, refAnchor{Segment: c.segIndex, Spine: c.spine, Block: c.block})
	}
	return matches, len(samples)
}

func refStage2Fuzzy(segNorm []normSeg, chapters []normChapter) ([]refAnchor, int) {
	type eligSeg struct {
		index int
		runes []rune
		grams map[string]struct{}
	}
	var eligible []eligSeg
	wanted3 := make(map[string]struct{})
	for _, seg := range segNorm {
		if len(seg.runes) >= 6 {
			g := runeNGrams(seg.runes, 3)
			eligible = append(eligible, eligSeg{index: seg.index, runes: seg.runes, grams: g})
			for k := range g {
				wanted3[k] = struct{}{}
			}
		}
	}
	if len(eligible) == 0 || len(wanted3) == 0 {
		return nil, len(eligible)
	}
	spineGrams := make(map[int]map[string]struct{})
	df := make(map[string]int)
	spineOrder := make(map[int]int, len(chapters))
	for pos, ch := range chapters {
		spineOrder[ch.spine] = pos
		foundInSpine := make(map[string]struct{})
		for _, blk := range ch.blocks {
			limit := len(blk.runes) - 2
			for j := 0; j < limit; j++ {
				g := string(blk.runes[j : j+3])
				if _, ok := wanted3[g]; ok {
					foundInSpine[g] = struct{}{}
				}
			}
		}
		if len(foundInSpine) > 0 {
			spineGrams[ch.spine] = foundInSpine
			for g := range foundInSpine {
				df[g]++
			}
		}
	}
	maxDF := len(chapters) / 8
	if maxDF < 6 {
		maxDF = 6
	}
	idf := make(map[string]float64)
	for g, c := range df {
		if c <= maxDF {
			idf[g] = 1.0 / float64(c)
		}
	}
	if len(idf) == 0 {
		return nil, len(eligible)
	}
	bucketCount := len(eligible) / 10
	if bucketCount < 1 {
		bucketCount = 1
	}
	if bucketCount > 6 {
		bucketCount = 6
	}
	bucketSize := (len(eligible) + bucketCount - 1) / bucketCount
	spineScores := make(map[int]float64)
	chosen := make(map[int]bool)
	for b := 0; b < bucketCount; b++ {
		start := b * bucketSize
		end := start + bucketSize
		if end > len(eligible) {
			end = len(eligible)
		}
		chunkGrams := make(map[string]struct{})
		for _, seg := range eligible[start:end] {
			for g := range seg.grams {
				if _, ok := idf[g]; ok {
					chunkGrams[g] = struct{}{}
				}
			}
		}
		if len(chunkGrams) == 0 {
			continue
		}
		type spScore struct {
			score float64
			spine int
		}
		var scored []spScore
		for sp, sGrams := range spineGrams {
			var score float64
			for g := range chunkGrams {
				if _, ok := sGrams[g]; ok {
					score += idf[g]
				}
			}
			if score > 0 {
				scored = append(scored, spScore{score: score, spine: sp})
			}
		}
		sort.Slice(scored, func(i, j int) bool {
			if scored[i].score != scored[j].score {
				return scored[i].score > scored[j].score
			}
			return scored[i].spine > scored[j].spine
		})
		top := 3
		if len(scored) < top {
			top = len(scored)
		}
		for _, sc := range scored[:top] {
			if prev := spineScores[sc.spine]; sc.score > prev {
				spineScores[sc.spine] = sc.score
			}
			idxPos := spineOrder[sc.spine]
			for nb := idxPos - 1; nb <= idxPos+1; nb++ {
				if nb >= 0 && nb < len(chapters) {
					nbSpine := chapters[nb].spine
					chosen[nbSpine] = true
					if _, exists := spineScores[nbSpine]; !exists {
						spineScores[nbSpine] = sc.score * 0.25
					}
				}
			}
		}
	}
	if len(chosen) == 0 {
		return nil, len(eligible)
	}
	if len(chosen) > 12 {
		list := make([]int, 0, len(chosen))
		for sp := range chosen {
			list = append(list, sp)
		}
		sort.Slice(list, func(i, j int) bool {
			if spineScores[list[i]] != spineScores[list[j]] {
				return spineScores[list[i]] > spineScores[list[j]]
			}
			return list[i] < list[j]
		})
		chosen = make(map[int]bool, 12)
		for _, sp := range list[:12] {
			chosen[sp] = true
		}
	}

	local5 := make(map[string]*sbLoc)
	amb5 := make(map[string]bool)
	inv3 := make(map[string][]sbLoc)
	dropped3 := make(map[string]bool)
	block3g := make(map[spineBlockKey]map[string]struct{})
	totalCandBlocks := 0
	for _, ch := range chapters {
		if !chosen[ch.spine] {
			continue
		}
		for _, blk := range ch.blocks {
			if len(blk.runes) < 3 {
				continue
			}
			totalCandBlocks++
			sb := spineBlockKey{spine: ch.spine, block: blk.blockIndex}
			block3g[sb] = runeNGrams(blk.runes, 3)
			for j := 0; j <= len(blk.runes)-5; j++ {
				k5 := string(blk.runes[j : j+5])
				if amb5[k5] {
					continue
				}
				if _, exists := local5[k5]; exists {
					delete(local5, k5)
					amb5[k5] = true
				} else {
					local5[k5] = &sbLoc{spine: ch.spine, block: blk.blockIndex, pos: j}
				}
			}
			for j := 0; j <= len(blk.runes)-3; j++ {
				k3 := string(blk.runes[j : j+3])
				if _, ok := wanted3[k3]; !ok || dropped3[k3] {
					continue
				}
				if len(inv3[k3]) >= 12 {
					dropped3[k3] = true
					delete(inv3, k3)
				} else {
					inv3[k3] = append(inv3[k3], sbLoc{spine: ch.spine, block: blk.blockIndex, pos: j})
				}
			}
		}
	}

	var candidates []refCandidate
	for _, seg := range eligible {
		u5Counts := make(map[spineBlockKey]int)
		inv3Counts := make(map[spineBlockKey]int)
		positions := make(map[spineBlockKey][]int)
		if len(seg.runes) >= 5 {
			seen5 := make(map[string]bool)
			for j := 0; j <= len(seg.runes)-5; j++ {
				k5 := string(seg.runes[j : j+5])
				if seen5[k5] {
					continue
				}
				seen5[k5] = true
				if loc := local5[k5]; loc != nil {
					sb := spineBlockKey{spine: loc.spine, block: loc.block}
					u5Counts[sb]++
					positions[sb] = append(positions[sb], loc.pos)
				}
			}
		}
		for k3 := range seg.grams {
			locs := inv3[k3]
			if len(locs) == 0 {
				continue
			}
			seen := make(map[spineBlockKey]bool)
			for _, loc := range locs {
				sb := spineBlockKey{spine: loc.spine, block: loc.block}
				if !seen[sb] {
					seen[sb] = true
					inv3Counts[sb]++
					positions[sb] = append(positions[sb], loc.pos)
				}
			}
		}
		candSet := make(map[spineBlockKey]bool)
		for sb, c := range u5Counts {
			if c >= 1 {
				candSet[sb] = true
			}
		}
		for sb, c := range inv3Counts {
			if c >= 2 {
				candSet[sb] = true
			}
		}
		if len(candSet) == 0 {
			continue
		}
		type rankItem struct {
			score float64
			u5    int
			dice3 float64
			sb    spineBlockKey
		}
		ranked := make([]rankItem, 0, len(candSet))
		for sb := range candSet {
			b3 := block3g[sb]
			denom := len(seg.grams)
			if len(b3) < denom {
				denom = len(b3)
			}
			overlap := 0
			for g := range seg.grams {
				if _, ok := b3[g]; ok {
					overlap++
				}
			}
			dice3 := 0.0
			if denom > 0 {
				dice3 = float64(overlap) / float64(denom)
			}
			u5 := u5Counts[sb]
			u5Bonus := u5
			if u5Bonus > 3 {
				u5Bonus = 3
			}
			score := dice3 + float64(u5Bonus)*0.25
			ranked = append(ranked, rankItem{score: score, u5: u5, dice3: dice3, sb: sb})
		}
		sort.Slice(ranked, func(i, j int) bool {
			if ranked[i].score != ranked[j].score {
				return ranked[i].score > ranked[j].score
			}
			if ranked[i].u5 != ranked[j].u5 {
				return ranked[i].u5 > ranked[j].u5
			}
			return ranked[i].dice3 > ranked[j].dice3
		})
		best := ranked[0]
		passesQuality := (best.u5 >= 1 && best.dice3 >= 0.25) || (best.dice3 >= 0.42 && len(seg.grams) >= 4)
		clearWinner := len(ranked) == 1 || (best.score-ranked[1].score) >= 0.08 || (best.u5 >= 1 && ranked[1].u5 == 0)
		if passesQuality && clearWinner {
			candidates = append(candidates, refCandidate{
				segIndex: seg.index,
				spine:    best.sb.spine,
				block:    best.sb.block,
				pos:      medianInt(positions[best.sb]),
			})
		}
	}
	order := lisCandidates(candidates)
	if len(order) == 0 {
		return nil, len(eligible)
	}
	matches := make([]refAnchor, 0, len(order))
	distinct := make(map[spineBlockKey]bool)
	for _, pos := range order {
		c := candidates[pos]
		matches = append(matches, refAnchor{Segment: c.segIndex, Spine: c.spine, Block: c.block})
		distinct[spineBlockKey{spine: c.spine, block: c.block}] = true
	}
	minHits := 3
	if len(eligible) <= 8 {
		minHits = 2
	}
	minDistinct := 2
	if totalCandBlocks < minDistinct {
		minDistinct = totalCandBlocks
	}
	if minDistinct < 1 {
		minDistinct = 1
	}
	spanLimit := len(matches)
	if spanLimit < 8 {
		spanLimit = 8
	}
	span := matches[len(matches)-1].Spine - matches[0].Spine
	if len(matches) >= minHits && len(matches)*10 >= len(eligible) && len(distinct) >= minDistinct && span <= spanLimit {
		return matches, len(eligible)
	}
	return nil, len(eligible)
}

// locateTranscriptReference runs the two-stage deterministic aligner matching Python books/references.py.
func locateTranscriptReference(segments []transcriptSegment, chapters []refChapter) refLocateResult {
	chList := make([]normChapter, 0, len(chapters))
	for _, ch := range chapters {
		nc := normChapter{spine: ch.Spine}
		for _, blk := range ch.Blocks {
			nc.blocks = append(nc.blocks, struct {
				blockIndex int
				runes      []rune
			}{blockIndex: blk.BlockIndex, runes: []rune(normalizeRefText(blk.Text))})
		}
		chList = append(chList, nc)
	}
	if len(segments) == 0 || len(chList) == 0 {
		return refLocateResult{Status: "insufficient", Sampled: 0, Hits: 0, Range: nil, Anchors: []refAnchor{}}
	}
	stride := (len(segments) + 1499) / 1500
	if stride < 1 {
		stride = 1
	}
	segNorm := make([]normSeg, 0, (len(segments)+stride-1)/stride)
	for i := 0; i < len(segments); i += stride {
		segNorm = append(segNorm, normSeg{index: i, runes: []rune(normalizeRefText(segments[i].Text))})
	}
	matches, sampled := refStage1Exact(segNorm, chList)
	if len(matches) >= 2 && len(matches)*10 >= sampled {
		return formatRefMatches(matches, sampled)
	}
	fuzzy, fuzzySampled := refStage2Fuzzy(segNorm, chList)
	if len(fuzzy) > 0 {
		return formatRefMatches(fuzzy, fuzzySampled)
	}
	s := fuzzySampled
	if s == 0 {
		s = sampled
	}
	return refLocateResult{Status: "insufficient", Sampled: s, Hits: 0, Range: nil, Anchors: []refAnchor{}}
}

// alignChapterBlocks aligns transcript segments onto a single chapter's blocks without interpolating gaps.
func alignChapterBlocks(segments []transcriptSegment, blocks []refBlock) []refParagraphAnchor {
	if len(segments) == 0 || len(blocks) == 0 {
		return []refParagraphAnchor{}
	}
	type ordLoc struct {
		order int
		pos   int
	}
	u6 := make(map[string]*ordLoc)
	amb6 := make(map[string]bool)
	inv3 := make(map[string][]ordLoc)
	dropped3 := make(map[string]bool)
	block3g := make(map[int]map[string]struct{})
	blockIndexByOrder := make([]int, len(blocks))
	hasNorm := false

	for ord, blk := range blocks {
		blockIndexByOrder[ord] = blk.BlockIndex
		r := []rune(normalizeRefText(blk.Text))
		if len(r) < 3 {
			continue
		}
		hasNorm = true
		block3g[ord] = runeNGrams(r, 3)
		for j := 0; j <= len(r)-6; j++ {
			k6 := string(r[j : j+6])
			if amb6[k6] {
				continue
			}
			if _, exists := u6[k6]; exists {
				delete(u6, k6)
				amb6[k6] = true
			} else {
				u6[k6] = &ordLoc{order: ord, pos: j}
			}
		}
		for j := 0; j <= len(r)-3; j++ {
			k3 := string(r[j : j+3])
			if dropped3[k3] {
				continue
			}
			if len(inv3[k3]) >= 12 {
				dropped3[k3] = true
				delete(inv3, k3)
			} else {
				inv3[k3] = append(inv3[k3], ordLoc{order: ord, pos: j})
			}
		}
	}
	if !hasNorm {
		return []refParagraphAnchor{}
	}

	var candidates []refCandidate
	for segIdx, seg := range segments {
		r := []rune(normalizeRefText(seg.Text))
		if len(r) < 6 {
			continue
		}
		var target *ordLoc
		counts6 := make(map[int]int)
		pos6 := make(map[int][]int)
		seen6 := make(map[string]bool)
		total6 := 0
		for j := 0; j <= len(r)-6; j++ {
			k6 := string(r[j : j+6])
			if seen6[k6] {
				continue
			}
			seen6[k6] = true
			if loc := u6[k6]; loc != nil {
				counts6[loc.order]++
				pos6[loc.order] = append(pos6[loc.order], loc.pos)
				total6++
			}
		}
		if len(counts6) > 0 {
			bestOrd, bestN := -1, -1
			for ord, n := range counts6 {
				if n > bestN {
					bestN = n
					bestOrd = ord
				}
			}
			if len(counts6) == 1 || (bestN >= 2 && bestN*2 > total6) {
				target = &ordLoc{order: bestOrd, pos: medianInt(pos6[bestOrd])}
			}
		}
		if target == nil {
			seg3g := runeNGrams(r, 3)
			inv3Counts := make(map[int]int)
			pos3 := make(map[int][]int)
			for k3 := range seg3g {
				locs := inv3[k3]
				if len(locs) == 0 {
					continue
				}
				seen := make(map[int]bool)
				for _, loc := range locs {
					if !seen[loc.order] {
						seen[loc.order] = true
						inv3Counts[loc.order]++
						pos3[loc.order] = append(pos3[loc.order], loc.pos)
					}
				}
			}
			type dItem struct {
				dice float64
				ord  int
			}
			var ranked []dItem
			for ord, c := range inv3Counts {
				if c < 2 {
					continue
				}
				b3 := block3g[ord]
				denom := len(seg3g)
				if len(b3) < denom {
					denom = len(b3)
				}
				overlap := 0
				for g := range seg3g {
					if _, ok := b3[g]; ok {
						overlap++
					}
				}
				dice := 0.0
				if denom > 0 {
					dice = float64(overlap) / float64(denom)
				}
				if dice >= 0.42 {
					ranked = append(ranked, dItem{dice: dice, ord: ord})
				}
			}
			if len(ranked) > 0 {
				sort.Slice(ranked, func(i, j int) bool {
					if ranked[i].dice != ranked[j].dice {
						return ranked[i].dice > ranked[j].dice
					}
					return ranked[i].ord > ranked[j].ord
				})
				if len(ranked) == 1 || (ranked[0].dice-ranked[1].dice) >= 0.08 {
					target = &ordLoc{order: ranked[0].ord, pos: medianInt(pos3[ranked[0].ord])}
				}
			}
		}
		if target != nil {
			candidates = append(candidates, refCandidate{
				segIndex: segIdx,
				spine:    0,
				block:    target.order,
				pos:      target.pos,
			})
		}
	}
	if len(candidates) == 0 {
		return []refParagraphAnchor{}
	}
	aggregated := make(map[int]*refParagraphAnchor)
	for _, pos := range lisCandidates(candidates) {
		c := candidates[pos]
		bi := blockIndexByOrder[c.block]
		seg := segments[c.segIndex]
		startMS := int64(math.Round(seg.Start * 1000))
		endMS := int64(math.Round(seg.End * 1000))
		if endMS < startMS {
			endMS = startMS
		}
		if existing, ok := aggregated[bi]; ok {
			if endMS > existing.EndMS {
				existing.EndMS = endMS
			}
		} else {
			aggregated[bi] = &refParagraphAnchor{
				BlockIndex:   bi,
				SegmentIndex: c.segIndex,
				StartMS:      startMS,
				EndMS:        endMS,
			}
		}
	}
	keys := make([]int, 0, len(aggregated))
	for k := range aggregated {
		keys = append(keys, k)
	}
	sort.Ints(keys)
	out := make([]refParagraphAnchor, 0, len(keys))
	for _, k := range keys {
		out = append(out, *aggregated[k])
	}
	return out
}

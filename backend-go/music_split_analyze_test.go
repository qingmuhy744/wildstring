package main

import (
	"context"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
)

type splitTestDip struct {
	start, end int
	power      float64
}

func splitTestPower(ms int, dips ...splitTestDip) []float64 {
	power := make([]float64, ms/splitFrameMS)
	for i := range power {
		power[i] = 0.04
	}
	for _, dip := range dips {
		for i := dip.start / splitFrameMS; i < dip.end/splitFrameMS; i++ {
			power[i] = dip.power
		}
	}
	return power
}

func TestSplitSilenceThresholds(t *testing.T) {
	// Preserve normal padding, a 2.48 s pause, a pause just above -45 dBFS
	// and one that would leave only 3.5 s between accepted cuts.
	power := splitTestPower(70000,
		splitTestDip{0, 14000, 0}, splitTestDip{20000, 22480, 0},
		splitTestDip{30000, 32500, 0.00004}, splitTestDip{39000, 41500, 0.00003},
		splitTestDip{45000, 48000, 0}, splitTestDip{55000, 70000, 0})
	got := suggestSplit(power, 70000, "合辑", "演唱会", 0)
	want := []splitSegment{
		{Index: 1, Title: "合辑 1", Version: "演唱会", EndMS: 39000},
		{Index: 2, Title: "合辑 2", Version: "演唱会", StartMS: 41500, EndMS: 55000},
	}
	trimmed := []splitSilence{{39000, 41500, 2500}, {55000, 70000, 15000}}
	if got.Mode != "silence" || !slices.Equal(got.Segments, want) || !slices.Equal(got.TrimmedSilences, trimmed) {
		t.Fatalf("got %s %+v, trims %+v", got.Mode, got.Segments, got.TrimmedSilences)
	}
}

func TestSplitMedleyHints(t *testing.T) {
	power := splitTestPower(180000, splitTestDip{38000, 42000, 0.001}, splitTestDip{124000, 128000, 0.002})
	got := suggestSplit(power, 180000, "日出 + 云 / 雨 (2012 Live)", "", 0)
	want := []splitSegment{
		{Index: 1, Title: "日出", Version: "2012 Live", EndMS: 40000},
		{Index: 2, Title: "云", Version: "2012 Live", StartMS: 40000, EndMS: 126000},
		{Index: 3, Title: "雨", Version: "2012 Live", StartMS: 126000, EndMS: 180000},
	}
	if got.Mode != "medley" || !slices.Equal(got.Segments, want) || got.TrimmedSilences == nil || len(got.TrimmedSilences) != 0 {
		t.Fatalf("got %s %+v, trims %+v", got.Mode, got.Segments, got.TrimmedSilences)
	}
	// The same dynamics without hints must never create medley cuts.
	for _, title := range []string{"独奏", "C++", "1/2/3/4/5/6/7/8/9"} {
		got = suggestSplit(power, 180000, title, "", 0)
		if got.Mode != "manual" || len(got.Segments) != 1 || got.Segments[0].Title != title {
			t.Fatalf("unexpected medley for %q: %+v", title, got.Segments)
		}
	}
	got = suggestSplit(power, 180000, "演出", "", 2)
	if got.Mode != "medley" || len(got.Segments) != 2 || got.Segments[0].EndMS != 40000 || got.Segments[1].Title != "演出 2" {
		t.Fatalf("explicit count: %+v", got.Segments)
	}
}

func TestSplitCombinesSilenceAndValley(t *testing.T) {
	power := splitTestPower(160000, splitTestDip{40000, 50000, 0}, splitTestDip{90000, 94000, 0.001})
	got := suggestSplit(power, 160000, "甲＋乙／丙（现场）", "", 0)
	if got.Mode != "medley" || len(got.Segments) != 3 || got.Segments[1].StartMS != 50000 || got.Segments[1].EndMS != 92000 ||
		got.Segments[2].Title != "丙" || got.Segments[2].Version != "现场" || !slices.Equal(got.TrimmedSilences, []splitSilence{{40000, 50000, 10000}}) {
		t.Fatalf("got %s %+v, trims %+v", got.Mode, got.Segments, got.TrimmedSilences)
	}
}

func TestSplitMedleyVersionLabels(t *testing.T) {
	for _, tc := range []struct{ title, second, version string }{
		{"甲 + 乙（人工剪辑）", "乙", "人工剪辑"},
		{"甲 / 乙 [2012 LIVE]", "乙", "2012 LIVE"},
		{"甲 + 乙（归途）", "乙（归途）", ""},
		{"甲 / 乙 (Alive)", "乙 (Alive)", ""},
	} {
		names, version := splitMedleyNames(tc.title)
		if !slices.Equal(names, []string{"甲", tc.second}) || version != tc.version {
			t.Errorf("%s: names %q version %q", tc.title, names, version)
		}
	}
}

func TestSplitRejectsWeakOrShortValleys(t *testing.T) {
	power := splitTestPower(130000, splitTestDip{20000, 24000, 0.001}, splitTestDip{48000, 49000, 0},
		splitTestDip{70000, 78000, 0.02}, splitTestDip{100000, 104000, 0.001})
	got := suggestSplit(power, 130000, "甲 + 乙", "", 2)
	if got.Mode != "manual" || !slices.Equal(got.Segments, []splitSegment{{Index: 1, Title: "甲 + 乙", EndMS: 130000}}) {
		t.Fatalf("unsupported cut: %+v", got.Segments)
	}
}

func TestSplitBoundsAndWaveform(t *testing.T) {
	power := splitTestPower(150000, splitTestDip{0, 15000, 0}, splitTestDip{140000, 150000, 0})
	for i := 20000; i < 140000; i += 8000 {
		clear(power[i/splitFrameMS : (i+3000)/splitFrameMS])
	}
	got := suggestSplit(power, 150000, "合辑", "", 0)
	if len(got.Segments) != 12 || got.Segments[0].StartMS != 15000 || got.Segments[11].EndMS != 150000 {
		t.Fatalf("segment bounds: %+v", got.Segments)
	}
	power = splitTestPower(120000, splitTestDip{60000, 120000, 0.01})
	got = suggestSplit(power, 120000, "独奏", "", 0)
	if len(got.Waveform) != 120 || got.Waveform[0] != 1 || math.Abs(got.Waveform[119]-0.5) > 1e-9 {
		t.Fatalf("normalized RMS: %v", got.Waveform)
	}
	clear(power)
	got = suggestSplit(power, 120000, "独奏", "", 2)
	if got.Mode != "manual" || !slices.Equal(got.Waveform, make([]float64, 120)) || len(got.Segments) != 1 || got.Segments[0].EndMS != 120000 {
		t.Fatalf("silent input: %+v", got)
	}
}

func splitTestFLAC(t testing.TB, source string) *os.File {
	t.Helper()
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg unavailable")
	}
	path := filepath.Join(t.TempDir(), "signal.flac")
	cmd := exec.Command("ffmpeg", "-v", "error", "-f", "lavfi", "-i", source, "-ac", "2", "-c:a", "flac", path)
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("generate FLAC: %v %s", err, output)
	}
	file, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { file.Close() })
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	return file
}

func TestAnalyzeSplitFLAC(t *testing.T) {
	file := splitTestFLAC(t, "sine=f=440:d=8[a];anullsrc=r=44100:cl=mono:d=2.5[b];sine=f=220:d=9.025[c];[a][b][c]concat=n=3:v=0:a=1")
	got, err := analyzeSplit(t.Context(), file, "甲 + 乙", "", 0)
	if err != nil {
		t.Fatal(err)
	}
	if got.DurationMS != 19525 || got.Mode != "silence" || len(got.Segments) != 2 ||
		!slices.Equal(got.TrimmedSilences, []splitSilence{{8000, 10500, 2500}}) {
		t.Fatalf("duration %d, %s %+v, trims %+v", got.DurationMS, got.Mode, got.Segments, got.TrimmedSilences)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := analyzeSplit(ctx, file, "甲", "", 0); err == nil {
		t.Fatal("canceled analysis succeeded")
	}
}

func BenchmarkAnalyzeSplitFLAC15Min(b *testing.B) {
	file := splitTestFLAC(b, "sine=f=440:r=44100:d=900")
	for b.Loop() {
		got, err := analyzeSplit(b.Context(), file, "合辑", "", 2)
		if err != nil || got.DurationMS != 900000 || got.Mode != "manual" {
			b.Fatalf("analysis: %v, duration %d, mode %s", err, got.DurationMS, got.Mode)
		}
	}
}

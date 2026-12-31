package main

import (
	"fmt"
	"reflect"
	"testing"
)

func TestFuseBookMatchesPreservesDistinctHighlights(t *testing.T) {
	exact := []object{
		{"page": 0, "excerpt": "first"},
		{"page": 1, "excerpt": "shared"},
		{"page": 1, "excerpt": "another highlight"},
	}
	semantic := []object{
		{"page": 2.0, "excerpt": "related"},
		{"page": 1.0, "excerpt": "shared page"},
		{"page": 2.0, "excerpt": "another chunk"},
		{"page": 1.0, "excerpt": "another shared chunk"},
		{"page": 3.0, "excerpt": "last"},
	}
	// The shared page wins. A repeated chunk must not outrank a tied exact hit.
	got := fuseBookMatches(exact, semantic, func(hit object) string { return fmt.Sprint(hit["page"]) })
	want := []object{exact[1], exact[0], semantic[0], exact[2], semantic[4]}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("unexpected ranking or duplicate hits: %v", got)
	}
}

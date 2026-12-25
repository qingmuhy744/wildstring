package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestSmartRulesValidation(t *testing.T) {
	cases := []struct {
		input string
		valid bool
	}{
		{`{"all":[{"is":{"loved":true}}]}`, true},
		{`{"any":[{"inTheRange":{"duration":[1,2]}}],"sort":"lastPlayed","order":"desc","limit":5000}`, true},
		{`{"all":[],"any":[]}`, false},
		{`{"all":[{"is":{"loved":1}}]}`, false},
		{`{"all":[{"inTheRange":{"duration":[2,1]}}]}`, false},
		{`{"all":[{"contains":{"title":"x"}}],"limit":1.0}`, false},
		{`{"all":[{"inTheLast":{"lastPlayed":0}}]}`, false},
		{`{"all":[{"is":{"genre":"x"}}]}`, false},
		{`{"all":[{"is":{"title":"x"}}],"extra":true}`, false},
		{`{"all":[{"all":[{"all":[{"all":[{"all":[{"all":[{"is":{"title":"x"}}]}]}]}]}]}]}`, false},
	}
	for _, c := range cases {
		_, err := parseSmart(json.RawMessage(c.input))
		if (err == nil) != c.valid {
			t.Errorf("%s: %v", c.input, err)
		}
	}
	rules := strings.TrimSuffix(strings.Repeat(`{"is":{"loved":true}},`, 50), ",")
	if _, err := parseSmart(json.RawMessage(`{"all":[` + rules + `]}`)); err == nil {
		t.Fatal("oversized group accepted")
	}
}

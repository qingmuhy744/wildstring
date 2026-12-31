package main

import (
	"encoding/json"
	"math"
	"testing"
)

func TestWorkerEmbeddingVectors(t *testing.T) {
	items := []embedItem{{ID: "a"}, {ID: "b"}}
	first, second := make([]float32, embeddingDim), make([]float32, embeddingDim)
	first[0], second[1] = 1, -1
	input, err := json.Marshal(object{
		"embedding_model": embeddingModel,
		"embedding_dim":   embeddingDim,
		"vectors":         []embedVector{{"a", first}, {"b", second}},
	})
	if err != nil {
		t.Fatal(err)
	}
	read := func() workerResult {
		var body workerResult
		if err := json.Unmarshal(input, &body); err != nil {
			t.Fatal(err)
		}
		return body
	}
	vectors, err := read().embeddingVectors(items)
	if err != nil || len(vectors) != 2 || vectors[0].ID != "a" || vectors[1].Embedding[1] != -1 {
		t.Fatalf("valid result: count=%d err=%v", len(vectors), err)
	}
	for name, change := range map[string]func(*workerResult){
		"model":     func(r *workerResult) { r.EmbeddingModel = "other" },
		"dimension": func(r *workerResult) { r.EmbeddingDim-- },
		"missing":   func(r *workerResult) { r.Vectors = r.Vectors[:1] },
		"extra":     func(r *workerResult) { r.Vectors = append(r.Vectors, r.Vectors[1]) },
		"duplicate": func(r *workerResult) { r.Vectors[1].ID = "a" },
		"order":     func(r *workerResult) { r.Vectors[0], r.Vectors[1] = r.Vectors[1], r.Vectors[0] },
		"length":    func(r *workerResult) { r.Vectors[1].Embedding = r.Vectors[1].Embedding[:2] },
		"null":      func(r *workerResult) { r.Vectors[1].Embedding[2] = nil },
		"string":    func(r *workerResult) { r.Vectors[1].Embedding[2] = "0" },
		"zero":      func(r *workerResult) { r.Vectors[1].Embedding[1] = float64(0) },
		"nan":       func(r *workerResult) { r.Vectors[1].Embedding[2] = math.NaN() },
		"overflow":  func(r *workerResult) { r.Vectors[1].Embedding[2] = math.MaxFloat64 },
	} {
		t.Run(name, func(t *testing.T) {
			body := read()
			change(&body)
			if result, err := body.embeddingVectors(items); err == nil || result != nil {
				t.Fatal("accepted an invalid or partial batch")
			}
		})
	}
}

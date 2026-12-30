package main

import (
	"context"
	"net"
	"net/http"
	"testing"
	"time"
)

func TestShutdownDrainsHTTPThenJoinsBackgroundWork(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, signal := context.WithCancel(t.Context())
	defer signal()
	s := &server{}
	stop := s.startBackground()
	draining := make(chan struct{})
	finished := make(chan struct{})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		signal()
		<-draining
		if s.baseCtx.Err() != nil {
			t.Error("worker lifetime ended before the last handler returned")
		}
		s.spawn(func(ctx context.Context) {
			<-ctx.Done()
			close(finished)
		})
		w.WriteHeader(http.StatusAccepted)
	})}
	srv.RegisterOnShutdown(func() { close(draining) })
	done := make(chan error, 1)
	go func() {
		err := serveHTTP(ctx, srv, listener)
		stop()
		done <- err
	}()
	client := http.Client{Timeout: 3 * time.Second}
	resp, err := client.Get("http://" + listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusAccepted {
		t.Fatal(resp.StatusCode)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("shutdown did not join accepted work")
	}
	select {
	case <-finished:
	default:
		t.Fatal("storage could close while work was still running")
	}
}

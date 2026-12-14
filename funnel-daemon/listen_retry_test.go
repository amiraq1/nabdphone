package main

import (
	"testing"
	"time"
)

func TestListenRetryPolicyBackoffProgressionAndReset(t *testing.T) {
	var p listenRetryPolicy
	want := []time.Duration{
		5 * time.Second,
		10 * time.Second,
		20 * time.Second,
		40 * time.Second,
		60 * time.Second,
		60 * time.Second,
	}
	for i, w := range want {
		_, got := p.onFailure("listen_failed", "funnel disabled")
		if got != w {
			t.Fatalf("attempt %d: got %v, want %v", i, got, w)
		}
	}

	p.onSuccess()
	emit, got := p.onFailure("listen_failed", "funnel disabled")
	if !emit {
		t.Fatalf("expected failure after reset to emit")
	}
	if got != 5*time.Second {
		t.Fatalf("after reset: got %v, want 5s", got)
	}
}

func TestListenRetryPolicyDeduplicatesIdenticalFailures(t *testing.T) {
	var p listenRetryPolicy

	if emit, _ := p.onFailure("listen_failed", "funnel disabled"); !emit {
		t.Fatalf("first failure should emit")
	}
	if emit, _ := p.onFailure("listen_failed", "funnel disabled"); emit {
		t.Fatalf("identical repeat failure should be suppressed")
	}
	if emit, _ := p.onFailure("listen_failed", "cert pending"); !emit {
		t.Fatalf("changed detail should emit")
	}
	if emit, _ := p.onFailure("listen_failed", "cert pending"); emit {
		t.Fatalf("repeat of new detail should be suppressed")
	}
	if emit, _ := p.onFailure("network", "cert pending"); !emit {
		t.Fatalf("changed code should emit")
	}
}

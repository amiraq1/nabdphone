package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type startupRetryBridge struct {
	fakeBridge
	calls        atomic.Int32
	failUntil    int32
	revokedEpoch int64
	gate         chan struct{}
}

func (b *startupRetryBridge) GetState(ctx context.Context) (appState, error) {
	n := b.calls.Add(1)
	if n <= b.failUntil {
		return appState{}, errors.New("channel unreachable")
	}
	if b.gate != nil {
		select {
		case <-b.gate:
		case <-ctx.Done():
			return appState{}, ctx.Err()
		}
	}
	return appState{RevokedEpoch: b.revokedEpoch}, nil
}

func TestStartStartupEpochSyncFailClosedThenRecovers(t *testing.T) {
	dir := t.TempDir()
	stateFile := filepath.Join(dir, "daemon-oauth.json")
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }

	// Persist a client + tokens in daemon-oauth.json from a previous run.
	initial := newOAuthStore(stateFile, clock)
	clientID, access, refresh := issueTestTokens(t, initial)

	// Simulate daemon restart where the first GetState call fails and subsequent
	// retry attempts block on gate until the test finishes its fail-closed assertions.
	reloaded := newOAuthStore(stateFile, clock)
	gate := make(chan struct{})
	bridge := &startupRetryBridge{failUntil: 1, revokedEpoch: 0, gate: gate}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	startStartupEpochSync(ctx, bridge, reloaded, 5*time.Millisecond)

	// Deterministically verify fail-closed state before gate is opened.
	if _, _, ok, reason := reloaded.ValidateAccessToken(access); ok || reason != "epoch_not_synced" {
		t.Fatalf("expected fail-closed epoch_not_synced before retry succeeds, got ok=%v reason=%s", ok, reason)
	}
	if _, ok := reloaded.GetClient(clientID); ok {
		t.Fatal("expected fail-closed GetClient while startup epoch sync has not succeeded")
	}
	rot := reloaded.RotateRefreshToken(refresh, clientID, "", "none")
	if rot.ErrCode != "temporarily_unavailable" {
		t.Fatalf("expected temporarily_unavailable for loaded refresh token while unsynced, got %q", rot.ErrCode)
	}

	// Verify HTTP /oauth/token returns 503 temporarily_unavailable for both
	// refresh_token and authorization_code grants while unsynced.
	srv := newDaemonServer("phone.tail1234.ts.net", reloaded, bridge, clock)
	for _, tc := range []struct {
		name string
		form string
	}{
		{
			name: "refresh_token",
			form: "grant_type=refresh_token&refresh_token=" + url.QueryEscape(refresh) + "&client_id=" + clientID,
		},
		{
			name: "authorization_code",
			form: "grant_type=authorization_code&code=dummy-code&client_id=" + clientID + "&code_verifier=dummy-verifier",
		},
	} {
		tokReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(tc.form))
		tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		tokRec := httptest.NewRecorder()
		srv.ServeHTTP(tokRec, tokReq)
		if tokRec.Code != http.StatusServiceUnavailable {
			t.Fatalf("%s: expected HTTP 503 on /oauth/token while unsynced, got %d (%s)", tc.name, tokRec.Code, tokRec.Body.String())
		}
		var errBody map[string]string
		if err := json.Unmarshal(tokRec.Body.Bytes(), &errBody); err != nil || errBody["error"] != "temporarily_unavailable" {
			t.Fatalf("%s: expected error=temporarily_unavailable, got %s", tc.name, tokRec.Body.String())
		}
	}

	// Open gate so the independent retry goroutine can complete without any incoming OAuth request.
	close(gate)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if gotClient, _, ok, _ := reloaded.ValidateAccessToken(access); ok && gotClient == clientID {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if gotClient, _, ok, reason := reloaded.ValidateAccessToken(access); !ok || gotClient != clientID {
		t.Fatalf("expected access token to validate after independent retry sync, got ok=%v reason=%s", ok, reason)
	}
	if gotCalls := bridge.calls.Load(); gotCalls < 2 {
		t.Fatalf("expected at least 2 GetState calls from retry loop, got %d", gotCalls)
	}

	// If a higher revoked_epoch arrives later, old tokens are wiped.
	if err := reloaded.SyncRevokedEpoch(1); err != nil {
		t.Fatalf("SyncRevokedEpoch(1) failed: %v", err)
	}
	if _, _, ok, reason := reloaded.ValidateAccessToken(access); ok || reason != "unknown_token" {
		t.Fatalf("expected token wipe after epoch 1, got ok=%v reason=%s", ok, reason)
	}
}

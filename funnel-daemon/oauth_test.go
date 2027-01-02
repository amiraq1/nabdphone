package main

import (
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testPKCEPair(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func issueTestTokens(t *testing.T, store *oauthStore) (clientID, access, refresh string) {
	t.Helper()
	reg := store.RegisterClient("test-client", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
	if reg.ErrCode != "" {
		t.Fatalf("RegisterClient failed: %s %s", reg.ErrCode, reg.ErrDesc)
	}
	verifier := "abcdefghijklmnopqrstuvwxyz0123456789-._~ABCD"
	code, errCode, errDesc := store.CreateAuthorizationCode(
		reg.Client.ClientID,
		"http://127.0.0.1:9999/cb",
		"phone:read",
		testPKCEPair(verifier),
		"",
	)
	if errCode != "" {
		t.Fatalf("CreateAuthorizationCode failed: %s %s", errCode, errDesc)
	}
	tok := store.ExchangeAuthorizationCode(
		code,
		reg.Client.ClientID,
		"http://127.0.0.1:9999/cb",
		true,
		verifier,
		"",
		"none",
	)
	if tok.ErrCode != "" {
		t.Fatalf("ExchangeAuthorizationCode failed: %s %s", tok.ErrCode, tok.ErrDesc)
	}
	return reg.Client.ClientID, tok.AccessToken, tok.RefreshToken
}

func assertNoTempFiles(t *testing.T, dir string) {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir(%s): %v", dir, err)
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".oauth-state-") {
			t.Fatalf("orphaned temp file left behind: %s", filepath.Join(dir, e.Name()))
		}
	}
}

func TestSaveLockedSuccessPermissionsAndReload(t *testing.T) {
	dir := t.TempDir()
	stateFile := filepath.Join(dir, "daemon-oauth.json")
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }

	store := newOAuthStore(stateFile, clock)
	clientID, access, refresh := issueTestTokens(t, store)

	info, err := os.Stat(stateFile)
	if err != nil {
		t.Fatalf("Stat(%s): %v", stateFile, err)
	}
	if perm := info.Mode().Perm(); perm != 0o600 {
		t.Fatalf("expected file mode 0600, got %#o", perm)
	}
	assertNoTempFiles(t, dir)

	reloaded := newOAuthStore(stateFile, clock)
	if _, ok := reloaded.GetClient(clientID); !ok {
		t.Fatalf("expected client %s after reload", clientID)
	}
	if gotClient, _, ok, reason := reloaded.ValidateAccessToken(access); !ok || gotClient != clientID {
		t.Fatalf("expected valid access token after reload, got ok=%v reason=%s", ok, reason)
	}
	rot := reloaded.RotateRefreshToken(refresh, clientID, "", "none")
	if rot.ErrCode != "" {
		t.Fatalf("expected refresh token to work after reload, got %s %s", rot.ErrCode, rot.ErrDesc)
	}
}

func TestSaveLockedFaultInjectionWriteAndRenameCleansTempFiles(t *testing.T) {
	for _, failStage := range []string{"write", "rename"} {
		t.Run("fail_at_"+failStage, func(t *testing.T) {
			dir := t.TempDir()
			stateFile := filepath.Join(dir, "daemon-oauth.json")
			now := time.Unix(1700000000, 0)
			store := newOAuthStore(stateFile, func() time.Time { return now })

			clientID, access, _ := issueTestTokens(t, store)
			beforeBytes, err := os.ReadFile(stateFile)
			if err != nil {
				t.Fatalf("ReadFile before failure: %v", err)
			}

			store.mu.Lock()
			store.saveStageHook = func(stage string) error {
				if stage == failStage {
					return errors.New("injected " + failStage + " failure")
				}
				return nil
			}
			store.mu.Unlock()

			if err := store.RevokeAll(); err == nil {
				t.Fatalf("expected RevokeAll error at stage %s", failStage)
			}
			if _, _, ok, reason := store.ValidateAccessToken(access); ok || reason != "unknown_token" {
				t.Fatalf("expected immediate in-memory rejection after RevokeAll, got ok=%v reason=%s", ok, reason)
			}
			assertNoTempFiles(t, dir)

			// Intact previous stateFile must not be replaced by a partial file.
			afterBytes, err := os.ReadFile(stateFile)
			if err != nil {
				t.Fatalf("ReadFile after failure: %v", err)
			}
			if string(afterBytes) != string(beforeBytes) {
				t.Fatal("expected original stateFile to remain intact when save fails before rename completes")
			}

			// Restarting the store must recover from tombstone by wiping tokens and
			// persisting the clean state, so the old token never comes back.
			restarted := newOAuthStore(stateFile, func() time.Time { return now })
			if _, ok := restarted.GetClient(clientID); ok {
				t.Fatal("expected revoked client to not return after RevokeAll tombstone recovery")
			}
			if _, _, ok, reason := restarted.ValidateAccessToken(access); ok || reason != "unknown_token" {
				t.Fatalf("expected restarted store to wipe old token via tombstone recovery, got ok=%v reason=%s", ok, reason)
			}
			if _, err := os.Stat(restarted.revocationTombstonePath()); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("expected tombstone to be removed after successful recovery save, got err=%v", err)
			}
		})
	}
}

func TestIndividualRevokeAndReplayPersistFailureRemainsFailClosedAcrossRestart(t *testing.T) {
	t.Run("revoke_token_persist_failure_restart", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		clock := func() time.Time { return now }
		store := newOAuthStore(stateFile, clock)

		clientID, access, _ := issueTestTokens(t, store)

		store.mu.Lock()
		store.saveStageHook = func(stage string) error {
			if stage == "rename" {
				return errors.New("injected rename failure")
			}
			return nil
		}
		store.mu.Unlock()

		revoked, err := store.RevokeToken(access, clientID, "", "none")
		if !revoked || err == nil {
			t.Fatalf("expected RevokeToken to report error, got revoked=%v err=%v", revoked, err)
		}
		if _, _, ok, reason := store.ValidateAccessToken(access); ok || reason != "revoked_token" {
			t.Fatalf("expected in-memory revoked_token, got ok=%v reason=%s", ok, reason)
		}

		// Simulate process restart loading the old daemon-oauth.json: tombstone recovery
		// must wipe tokens and RegisterClient must never resurrect the revoked token.
		restarted := newOAuthStore(stateFile, clock)
		restarted.RegisterClient("x", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
		if _, _, ok, reason := restarted.ValidateAccessToken(access); ok {
			t.Fatalf("revoked token came back (reason=%s)", reason)
		}
	})

	t.Run("code_replay_persist_failure_restart", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		clock := func() time.Time { return now }
		store := newOAuthStore(stateFile, clock)

		reg := store.RegisterClient("replay-client", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
		if reg.ErrCode != "" {
			t.Fatalf("RegisterClient: %s", reg.ErrCode)
		}
		verifier := "abcdefghijklmnopqrstuvwxyz0123456789-._~REPLAY"
		code, cErr, _ := store.CreateAuthorizationCode(reg.Client.ClientID, "http://127.0.0.1:9999/cb", "phone:read", testPKCEPair(verifier), "")
		if cErr != "" {
			t.Fatalf("CreateAuthorizationCode: %s", cErr)
		}
		tok := store.ExchangeAuthorizationCode(code, reg.Client.ClientID, "http://127.0.0.1:9999/cb", true, verifier, "", "none")
		if tok.ErrCode != "" {
			t.Fatalf("ExchangeAuthorizationCode: %s", tok.ErrCode)
		}

		store.mu.Lock()
		store.saveStageHook = func(stage string) error {
			if stage == "rename" {
				return errors.New("injected rename failure")
			}
			return nil
		}
		store.mu.Unlock()

		// Replay the used code: family must be revoked in memory and tombstone written.
		replayRes := store.ExchangeAuthorizationCode(code, reg.Client.ClientID, "http://127.0.0.1:9999/cb", true, verifier, "", "none")
		if replayRes.ErrCode != "invalid_grant" {
			t.Fatalf("expected invalid_grant on replay, got %q", replayRes.ErrCode)
		}
		if _, _, ok, reason := store.ValidateAccessToken(tok.AccessToken); ok || reason != "revoked_token" {
			t.Fatalf("expected revoked_token in memory after replay, got ok=%v reason=%s", ok, reason)
		}

		// Simulate process restart loading the old daemon-oauth.json: old token must be wiped.
		restarted := newOAuthStore(stateFile, clock)
		restarted.RegisterClient("x", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
		if _, _, ok, reason := restarted.ValidateAccessToken(tok.AccessToken); ok {
			t.Fatalf("revoked token from replay came back (reason=%s)", reason)
		}
	})
}

func TestRegisterTokenAndHTTPEndpointsFailClosedOnPersistError(t *testing.T) {
	dir := t.TempDir()
	stateFile := filepath.Join(dir, "daemon-oauth.json")
	now := time.Unix(1700000000, 0)
	store := newOAuthStore(stateFile, func() time.Time { return now })

	clientID, access, refresh := issueTestTokens(t, store)

	store.mu.Lock()
	store.saveStageHook = func(stage string) error {
		if stage == "write" {
			return errors.New("injected write failure")
		}
		return nil
	}
	store.mu.Unlock()

	// 1. RegisterClient rollback + HTTP 500
	srv := newDaemonServer("phone.tail1234.ts.net", store, &fakeBridge{state: appState{PairingWindowOpen: true}}, func() time.Time { return now })
	regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{"client_name":"blocked","redirect_uris":["http://127.0.0.1:9999/cb"]}`))
	regRec := httptest.NewRecorder()
	srv.ServeHTTP(regRec, regReq)
	if regRec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on RegisterClient persist failure, got %d (%s)", regRec.Code, regRec.Body.String())
	}
	store.mu.Lock()
	clientCount := len(store.clients)
	store.mu.Unlock()
	if clientCount != 1 {
		t.Fatalf("expected failed RegisterClient to roll back in-memory client, got %d", clientCount)
	}

	// 2. ExchangeAuthorizationCode rollback + HTTP 500
	verifier := "abcdefghijklmnopqrstuvwxyz0123456789-._~WXYZ"
	code, cErr, _ := store.CreateAuthorizationCode(clientID, "http://127.0.0.1:9999/cb", "phone:read", testPKCEPair(verifier), "")
	if cErr != "" {
		t.Fatalf("CreateAuthorizationCode failed: %s", cErr)
	}
	exRes := store.ExchangeAuthorizationCode(code, clientID, "http://127.0.0.1:9999/cb", true, verifier, "", "none")
	if exRes.ErrCode != "server_error" {
		t.Fatalf("expected server_error on ExchangeAuthorizationCode persist failure, got %q", exRes.ErrCode)
	}
	store.mu.Lock()
	tokenCount := len(store.tokens)
	store.mu.Unlock()
	if tokenCount != 2 {
		t.Fatalf("expected failed ExchangeAuthorizationCode to roll back new tokens (leaving 2), got %d", tokenCount)
	}

	// 3. RotateRefreshToken rollback + HTTP 500
	rotReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader("grant_type=refresh_token&refresh_token="+url.QueryEscape(refresh)+"&client_id="+clientID))
	rotReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	rotRec := httptest.NewRecorder()
	srv.ServeHTTP(rotRec, rotReq)
	if rotRec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on RotateRefreshToken persist failure, got %d (%s)", rotRec.Code, rotRec.Body.String())
	}
	store.mu.Lock()
	tokenCountAfterRotate := len(store.tokens)
	prevRefresh := store.tokens[sha256Hex(refresh)]
	store.mu.Unlock()
	if tokenCountAfterRotate != 2 {
		t.Fatalf("expected failed RotateRefreshToken to roll back new tokens (leaving 2), got %d", tokenCountAfterRotate)
	}
	if prevRefresh.Revoked || prevRefresh.ReplacedByHash != "" {
		t.Fatal("expected previous refresh token record to be restored on persist failure")
	}

	// 4. handleRevoke must return HTTP 500 (never 200 OK) when saveLocked fails.
	revReq := httptest.NewRequest(http.MethodPost, "/oauth/revoke", strings.NewReader("token="+url.QueryEscape(access)+"&client_id="+clientID))
	revReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	revRec := httptest.NewRecorder()
	srv.ServeHTTP(revRec, revReq)
	if revRec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on handleRevoke persist failure, got %d (%s)", revRec.Code, revRec.Body.String())
	}
	if _, _, ok, reason := store.ValidateAccessToken(access); ok || reason != "revoked_token" {
		t.Fatalf("expected access token to be revoked in memory despite persist error, got ok=%v reason=%s", ok, reason)
	}
	assertNoTempFiles(t, dir)
}

func TestSyncRevokedEpochDirtyRetryAndDirSyncAndTombstoneFailure(t *testing.T) {
	t.Run("sync_epoch_dirty_retries_same_epoch", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		store := newOAuthStore(stateFile, func() time.Time { return now })

		_, access, _ := issueTestTokens(t, store)

		failSave := true
		store.mu.Lock()
		store.saveStageHook = func(stage string) error {
			if failSave && stage == "rename" {
				return errors.New("injected rename failure")
			}
			return nil
		}
		store.mu.Unlock()

		if err := store.SyncRevokedEpoch(2); err == nil {
			t.Fatal("expected SyncRevokedEpoch(2) to fail when rename fails")
		}
		if _, _, ok, reason := store.ValidateAccessToken(access); ok || reason != "unknown_token" {
			t.Fatalf("expected in-memory wipe after SyncRevokedEpoch(2), got ok=%v reason=%s", ok, reason)
		}

		// Retry with the exact same epoch=2 after disk recovers: dirty flag must force saveLocked().
		failSave = false
		if err := store.SyncRevokedEpoch(2); err != nil {
			t.Fatalf("expected SyncRevokedEpoch(2) retry to succeed, got %v", err)
		}
		if _, err := os.Stat(store.revocationTombstonePath()); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("expected tombstone removed after dirty retry save, got err=%v", err)
		}
		reloaded := newOAuthStore(stateFile, func() time.Time { return now })
		if reloaded.revokedEpoch != 2 {
			t.Fatalf("expected persisted revoked_epoch=2 after dirty retry, got %d", reloaded.revokedEpoch)
		}
	})

	t.Run("dir_sync_failure_after_rename_avoids_split_brain", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		store := newOAuthStore(stateFile, func() time.Time { return now })

		store.mu.Lock()
		store.saveStageHook = func(stage string) error {
			if stage == "dir_sync" {
				return errors.New("injected dir_sync failure")
			}
			return nil
		}
		store.mu.Unlock()

		// Because os.Rename already committed the file on disk, RegisterClient and
		// RotateRefreshToken must return success (not 500) so clients do not replay.
		reg := store.RegisterClient("dir-sync-client", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
		if reg.ErrCode != "" {
			t.Fatalf("expected RegisterClient to succeed when only post-rename dir_sync fails, got %s", reg.ErrCode)
		}
		if _, ok := store.GetClient(reg.Client.ClientID); !ok {
			t.Fatal("expected client in memory to match committed disk state")
		}
		verifier := "abcdefghijklmnopqrstuvwxyz0123456789-._~DIRSYNC"
		code, cErr, _ := store.CreateAuthorizationCode(reg.Client.ClientID, "http://127.0.0.1:9999/cb", "phone:read", testPKCEPair(verifier), "")
		if cErr != "" {
			t.Fatalf("CreateAuthorizationCode failed: %s", cErr)
		}
		ex := store.ExchangeAuthorizationCode(code, reg.Client.ClientID, "http://127.0.0.1:9999/cb", true, verifier, "", "none")
		if ex.ErrCode != "" {
			t.Fatalf("expected ExchangeAuthorizationCode to succeed on dir_sync failure, got %s", ex.ErrCode)
		}
		rot1 := store.RotateRefreshToken(ex.RefreshToken, reg.Client.ClientID, "", "none")
		if rot1.ErrCode != "" || rot1.RefreshToken == "" {
			t.Fatalf("expected RotateRefreshToken to succeed on dir_sync failure, got err=%q", rot1.ErrCode)
		}
		rot2 := store.RotateRefreshToken(rot1.RefreshToken, reg.Client.ClientID, "", "none")
		if rot2.ErrCode != "" {
			t.Fatalf("expected new refresh token from dir_sync rotation to work, got err=%q", rot2.ErrCode)
		}
		reloaded := newOAuthStore(stateFile, func() time.Time { return now })
		if _, ok := reloaded.GetClient(reg.Client.ClientID); !ok {
			t.Fatal("expected client on disk after rename")
		}

		// RevokeAll on dir_sync failure must return error and keep tombstone on disk.
		if err := store.RevokeAll(); !errors.Is(err, errDirSync) {
			t.Fatalf("expected errDirSync on RevokeAll dir_sync failure, got %v", err)
		}
		if _, err := os.Stat(store.revocationTombstonePath()); err != nil {
			t.Fatalf("expected tombstone preserved when RevokeAll dir_sync fails, got %v", err)
		}
	})

	t.Run("both_save_and_tombstone_fail_still_rejects_in_memory", func(t *testing.T) {
		dir := t.TempDir()
		blocker := filepath.Join(dir, "not-a-dir")
		if err := os.WriteFile(blocker, []byte("x"), 0o600); err != nil {
			t.Fatalf("WriteFile: %v", err)
		}
		now := time.Unix(1700000000, 0)
		store := newOAuthStore("", func() time.Time { return now })
		clientID, access, _ := issueTestTokens(t, store)

		store.mu.Lock()
		store.stateFile = filepath.Join(blocker, "daemon-oauth.json")
		store.mu.Unlock()

		revoked, err := store.RevokeToken(access, clientID, "", "none")
		if !revoked || err == nil {
			t.Fatalf("expected (true, err) when both save and tombstone fail, got (%v, %v)", revoked, err)
		}
		if _, _, ok, reason := store.ValidateAccessToken(access); ok || reason != "revoked_token" {
			t.Fatalf("expected in-memory revoked_token even when tombstone write fails, got ok=%v reason=%s", ok, reason)
		}
	})

	t.Run("sync_epoch_clears_tombstone_lock", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		store := newOAuthStore(stateFile, func() time.Time { return now })

		store.mu.Lock()
		store.tombstoneLocked = true
		store.mu.Unlock()

		if err := store.SyncRevokedEpoch(0); err != nil {
			t.Fatalf("expected SyncRevokedEpoch(0) to recover tombstoneLocked, got %v", err)
		}
		store.mu.Lock()
		locked := store.isEpochLockedLocked()
		tombLocked := store.tombstoneLocked
		store.mu.Unlock()
		if locked || tombLocked {
			t.Fatalf("expected tombstone lock cleared after SyncRevokedEpoch(0), got locked=%v tombstoneLocked=%v", locked, tombLocked)
		}
	})

	t.Run("save_clears_epoch_persist_dirty_so_new_client_survives_resync", func(t *testing.T) {
		dir := t.TempDir()
		stateFile := filepath.Join(dir, "daemon-oauth.json")
		now := time.Unix(1700000000, 0)
		store := newOAuthStore(stateFile, func() time.Time { return now })

		failRename := true
		store.mu.Lock()
		store.saveStageHook = func(stage string) error {
			if failRename && stage == "rename" {
				return errors.New("injected rename failure")
			}
			return nil
		}
		store.mu.Unlock()

		if err := store.SyncRevokedEpoch(1); err == nil {
			t.Fatal("expected SyncRevokedEpoch(1) to fail at rename")
		}

		failRename = false
		reg := store.RegisterClient("new-after-sync-fail", []string{"http://127.0.0.1:9999/cb"}, "phone:read", "none")
		if reg.ErrCode != "" {
			t.Fatalf("RegisterClient failed: %s %s", reg.ErrCode, reg.ErrDesc)
		}

		if err := store.SyncRevokedEpoch(1); err != nil {
			t.Fatalf("SyncRevokedEpoch(1) failed: %v", err)
		}
		if _, ok := store.GetClient(reg.Client.ClientID); !ok {
			t.Fatal("expected newly registered client to survive SyncRevokedEpoch(1) after dirty was cleared by saveLocked")
		}
	})
}

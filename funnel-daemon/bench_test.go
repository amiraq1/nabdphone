package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

type noopBenchBridge struct{}

func (noopBenchBridge) GetState(context.Context) (appState, error) {
	return appState{Paused: false, ControlEnabled: true}, nil
}

func (noopBenchBridge) ApprovePairing(context.Context, string, string) (pairingApprovalResult, error) {
	return pairingApprovalResult{OK: true}, nil
}

func (noopBenchBridge) CompletePairing(context.Context, string, string) (pairingCompleteResult, error) {
	return pairingCompleteResult{OK: true}, nil
}

func (noopBenchBridge) CallTool(context.Context, string, json.RawMessage, string, []string) (toolCallResult, error) {
	return toolCallResult{HTTPStatus: 200, Text: `{"ok":true}`, LogResult: "ok"}, nil
}

func (noopBenchBridge) LogOperation(context.Context, string, string, string) {}

// BenchmarkDaemonMCPCallTool measures funnel-daemon CPU/IPC overhead excluding Tailnet/network RTT.
func BenchmarkDaemonMCPCallTool(b *testing.B) {
	now := time.Unix(1700000000, 0)
	store := newOAuthStore("", func() time.Time { return now })
	reg := store.RegisterClient("Bench", []string{"https://bench.example/cb"}, scopeRead, "none")
	verifier := "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])
	code, _, errCode := store.CreateAuthorizationCode(reg.Client.ClientID, "https://bench.example/cb", scopeRead, challenge, "sess-1")
	if errCode != "" {
		b.Fatalf("CreateAuthorizationCode failed: %s", errCode)
	}
	tok := store.ExchangeAuthorizationCode(code, reg.Client.ClientID, "https://bench.example/cb", true, verifier, "", "none")
	if tok.ErrCode != "" {
		b.Fatalf("ExchangeAuthorizationCode failed: %s", tok.ErrCode)
	}

	srv := newDaemonServer("phone.tail1234.ts.net", store, noopBenchBridge{}, func() time.Time { return now })
	payload := []byte(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}`)

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		req := httptest.NewRequest(http.MethodPost, "https://phone.tail1234.ts.net/mcp", bytes.NewReader(payload))
		req.Host = "phone.tail1234.ts.net"
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+tok.AccessToken)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			b.Fatalf("unexpected status %d", rec.Code)
		}
		if rec.Header().Get("Server-Timing") != "" {
			b.Fatal("Server-Timing must never be emitted on Funnel responses")
		}
	}
}

func BenchmarkDaemonChannelSigning(b *testing.B) {
	secret := []byte("0123456789abcdef0123456789abcdef")
	body := []byte(`{"name":"phone_status","client_id":"c1","scopes":["phone:read"],"revoked_epoch":0}`)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sig := signChannelRequest(secret, http.MethodPost, "/channel/tool/call", "1700000000000", body)
		if !verifyChannelSignature(sig, sig) {
			b.Fatal("verify failed")
		}
	}
}

func BenchmarkChannelLoopbackTCP(b *testing.B) {
	now := time.Unix(1700000000, 0)
	secret := "0123456789abcdef0123456789abcdef"
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		respBody := []byte(`{"http_status":200,"is_error":false,"text":"{\"ok\":true}","log_result":"ok","revoked_epoch":0}`)
		respTs := strconv.FormatInt(now.UnixMilli(), 10)
		w.Header().Set(channelHeaderTs, respTs)
		w.Header().Set(channelHeaderSig, signChannelResponse([]byte(secret), 200, respTs, respBody))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(respBody)
	}))
	defer ts.Close()
	addr := strings.TrimPrefix(ts.URL, "http://")

	for _, disableKeepAlive := range []bool{true, false} {
		name := "keepalive=true"
		if disableKeepAlive {
			name = "keepalive=false"
		}
		b.Run(name, func(b *testing.B) {
			client := newChannelClient(addr, secret, nil)
			client.clock = func() time.Time { return now }
			client.http = &http.Client{
				Timeout: 5 * time.Second,
				Transport: &http.Transport{
					DisableKeepAlives: disableKeepAlive,
				},
			}
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				if _, err := client.CallTool(context.Background(), "phone_status", nil, "c1", []string{scopeRead}); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}

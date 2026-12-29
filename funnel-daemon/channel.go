package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const (
	channelHeaderTs           = "X-Nabd-Channel-Ts"
	channelHeaderSig          = "X-Nabd-Channel-Sig"
	channelHeaderRevokedEpoch = "X-Nabd-Revoked-Epoch"
	channelMaxSkewMs          = 60_000
)

type appState struct {
	PairingWindowOpen    bool  `json:"pairing_window_open"`
	Paused               bool  `json:"paused"`
	ControlEnabled       bool  `json:"control_enabled"`
	AllowControlInFunnel bool  `json:"allow_control_in_funnel"`
	FreeControl          bool  `json:"free_control"`
	RevokedEpoch         int64 `json:"revoked_epoch"`
}

type pairingApprovalResult struct {
	OK           bool   `json:"ok"`
	Status       string `json:"status,omitempty"`
	SessionID    string `json:"session_id,omitempty"`
	RetryAfterMs int64  `json:"retry_after_ms,omitempty"`
	RevokedEpoch int64  `json:"revoked_epoch,omitempty"`
}

type pairingCompleteResult struct {
	OK           bool   `json:"ok"`
	Reason       string `json:"reason,omitempty"`
	RevokedEpoch int64  `json:"revoked_epoch,omitempty"`
}

type toolCallResult struct {
	HTTPStatus      int    `json:"http_status"`
	IsError         bool   `json:"is_error"`
	Text            string `json:"text"`
	LogResult       string `json:"log_result"`
	ImageJpegBase64 string `json:"image_jpeg_base64,omitempty"`
	RevokedEpoch    int64  `json:"revoked_epoch,omitempty"`
}

// appBridge abstracts the authenticated local channel to the Android app.
type appBridge interface {
	GetState(ctx context.Context) (appState, error)
	ApprovePairing(ctx context.Context, pairingCode, clientID string) (pairingApprovalResult, error)
	CompletePairing(ctx context.Context, clientID, sessionID string) (pairingCompleteResult, error)
	CallTool(ctx context.Context, name string, args json.RawMessage, clientID string, scopes []string) (toolCallResult, error)
	LogOperation(ctx context.Context, tool, clientID, result string)
}

type channelClient struct {
	baseURL  string
	secret   []byte
	http     *http.Client
	clock    func() time.Time
	onRevoke func(epoch int64)
	epochFn  func() int64
}

func newChannelClient(addr, secret string, onRevoke func(epoch int64)) *channelClient {
	return &channelClient{
		baseURL: "http://" + addr,
		secret:  []byte(secret),
		http: &http.Client{
			Timeout: 35 * time.Second,
			Transport: &http.Transport{
				MaxIdleConns:        2,
				MaxIdleConnsPerHost: 2,
				IdleConnTimeout:     25 * time.Second,
			},
		},
		clock:    time.Now,
		onRevoke: onRevoke,
	}
}

func (c *channelClient) currentEpoch() int64 {
	if c.epochFn != nil {
		return c.epochFn()
	}
	return 0
}

func channelBodyHash(body []byte) string {
	sum := sha256.Sum256(body)
	return hex.EncodeToString(sum[:])
}

func signChannelRequest(secret []byte, method, path, ts string, body []byte) string {
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(strings.ToUpper(method) + "\n" + path + "\n" + ts + "\n" + channelBodyHash(body)))
	return hex.EncodeToString(mac.Sum(nil))
}

func signChannelResponse(secret []byte, status int, ts string, body []byte) string {
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(strconv.Itoa(status) + "\n" + ts + "\n" + channelBodyHash(body)))
	return hex.EncodeToString(mac.Sum(nil))
}

func verifyChannelSignature(expectedHex, presentedHex string) bool {
	exp, err1 := hex.DecodeString(strings.TrimSpace(expectedHex))
	pres, err2 := hex.DecodeString(strings.TrimSpace(presentedHex))
	if err1 != nil || err2 != nil || len(exp) == 0 || len(exp) != len(pres) {
		return false
	}
	return hmac.Equal(exp, pres)
}

func (c *channelClient) doJSON(ctx context.Context, method, path string, reqPayload any, out any) error {
	var bodyBytes []byte
	if reqPayload != nil {
		var err error
		bodyBytes, err = json.Marshal(reqPayload)
		if err != nil {
			return err
		}
	}
	nowMs := c.clock().UnixMilli()
	ts := strconv.FormatInt(nowMs, 10)
	sig := signChannelRequest(c.secret, method, path, ts, bodyBytes)

	var bodyReader io.Reader
	if len(bodyBytes) > 0 {
		bodyReader = bytes.NewReader(bodyBytes)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, bodyReader)
	if err != nil {
		return err
	}
	if len(bodyBytes) > 0 {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set(channelHeaderTs, ts)
	req.Header.Set(channelHeaderSig, sig)
	req.Header.Set(channelHeaderRevokedEpoch, strconv.FormatInt(c.currentEpoch(), 10))

	resp, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return err
	}

	respTs := resp.Header.Get(channelHeaderTs)
	respSig := resp.Header.Get(channelHeaderSig)
	parsedTs, err := strconv.ParseInt(strings.TrimSpace(respTs), 10, 64)
	if err != nil {
		return errors.New("untrusted channel response timestamp")
	}
	diff := c.clock().UnixMilli() - parsedTs
	if diff < -channelMaxSkewMs || diff > channelMaxSkewMs {
		return errors.New("stale channel response timestamp")
	}
	expectedRespSig := signChannelResponse(c.secret, resp.StatusCode, respTs, respBytes)
	if !verifyChannelSignature(expectedRespSig, respSig) {
		return errors.New("invalid channel response signature")
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("channel error status %d", resp.StatusCode)
	}
	if out != nil {
		if err := json.Unmarshal(respBytes, out); err != nil {
			return err
		}
	}
	return nil
}

func (c *channelClient) checkEpoch(epoch int64) {
	if epoch > 0 && c.onRevoke != nil {
		c.onRevoke(epoch)
	}
}

func (c *channelClient) GetState(ctx context.Context) (appState, error) {
	var st appState
	err := c.doJSON(ctx, http.MethodGet, "/channel/state", nil, &st)
	if err == nil {
		c.checkEpoch(st.RevokedEpoch)
	}
	return st, err
}

func (c *channelClient) ApprovePairing(ctx context.Context, pairingCode, clientID string) (pairingApprovalResult, error) {
	req := map[string]any{
		"pairing_code":  pairingCode,
		"client_id":     clientID,
		"revoked_epoch": c.currentEpoch(),
	}
	var res pairingApprovalResult
	err := c.doJSON(ctx, http.MethodPost, "/channel/pairing/approve", req, &res)
	if err == nil {
		c.checkEpoch(res.RevokedEpoch)
	}
	return res, err
}

func (c *channelClient) CompletePairing(ctx context.Context, clientID, sessionID string) (pairingCompleteResult, error) {
	req := map[string]any{
		"client_id":     clientID,
		"session_id":    sessionID,
		"revoked_epoch": c.currentEpoch(),
	}
	var res pairingCompleteResult
	err := c.doJSON(ctx, http.MethodPost, "/channel/pairing/complete", req, &res)
	if err == nil {
		c.checkEpoch(res.RevokedEpoch)
	}
	return res, err
}

func (c *channelClient) CallTool(ctx context.Context, name string, args json.RawMessage, clientID string, scopes []string) (toolCallResult, error) {
	req := map[string]any{
		"name":          name,
		"client_id":     clientID,
		"scopes":        scopes,
		"revoked_epoch": c.currentEpoch(),
	}
	if len(args) > 0 {
		req["arguments"] = json.RawMessage(args)
	}
	var res toolCallResult
	err := c.doJSON(ctx, http.MethodPost, "/channel/tool/call", req, &res)
	if err == nil {
		c.checkEpoch(res.RevokedEpoch)
	}
	return res, err
}

func (c *channelClient) LogOperation(ctx context.Context, tool, clientID, result string) {
	req := map[string]any{
		"tool":          tool,
		"client_id":     clientID,
		"result":        result,
		"revoked_epoch": c.currentEpoch(),
	}
	_ = c.doJSON(ctx, http.MethodPost, "/channel/log", req, nil)
}

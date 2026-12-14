package main

import "time"

const (
	listenBackoffBase = 5 * time.Second
	listenBackoffMax  = 60 * time.Second
)

// listenRetryPolicy tracks exponential backoff and failure deduplication for listenWithRetry.
// Backoff doubles from 5s up to 60s and resets on success; failure events are emitted only when
// the coarse error code or redacted detail changes.
type listenRetryPolicy struct {
	attempt    int
	lastCode   string
	lastDetail string
}

func (p *listenRetryPolicy) onFailure(code, detail string) (emit bool, delay time.Duration) {
	emit = code != p.lastCode || detail != p.lastDetail
	if emit {
		p.lastCode = code
		p.lastDetail = detail
	}
	shift := p.attempt
	if shift > 4 {
		shift = 4 // 5s * 2^4 = 80s > 60s cap
	}
	delay = listenBackoffBase << shift
	if delay > listenBackoffMax {
		delay = listenBackoffMax
	}
	p.attempt++
	return emit, delay
}

func (p *listenRetryPolicy) onSuccess() {
	p.attempt = 0
	p.lastCode = ""
	p.lastDetail = ""
}

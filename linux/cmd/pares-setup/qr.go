package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"os/user"
	"time"

	"github.com/mamylinx/pares/linux/internal/pares"
	qrcode "github.com/skip2/go-qrcode"
)

// pairingPayload is the JSON document encoded in the pairing QR code.
type pairingPayload struct {
	V  int    `json:"v"`
	H  string `json:"h"`
	P  int    `json:"p"`
	U  string `json:"u"`
	FP string `json:"fp"`
	K  string `json:"k"`
}

func newPairingPayload(host string, port int, account, fingerprint string, session pares.TempPairingSession) pairingPayload {
	return pairingPayload{
		V:  1,
		H:  host,
		P:  port,
		U:  account,
		FP: fingerprint,
		K:  base64.RawURLEncoding.EncodeToString(session.PrivateKey),
	}
}

// createPairingQR creates the single-use pairing key and the QR code that
// carries it to the phone. The key is removed if any later step fails.
func createPairingQR(store pares.Store, status pares.SSHStatus, ttl time.Duration) (pares.TempPairingSession, *qrcode.QRCode, error) {
	host, err := pares.PrimaryAddress()
	if err != nil {
		return pares.TempPairingSession{}, nil, err
	}
	fingerprint, err := pares.HostKeyFingerprint()
	if err != nil {
		return pares.TempPairingSession{}, nil, err
	}
	account, err := user.Current()
	if err != nil {
		return pares.TempPairingSession{}, nil, err
	}
	session, err := store.CreateTempPairingKey(ttl)
	if err != nil {
		return pares.TempPairingSession{}, nil, err
	}
	data, err := json.Marshal(newPairingPayload(host, status.Port, account.Username, fingerprint, session))
	if err != nil {
		_ = store.RemoveTempPairingKey(session.SessionID)
		return pares.TempPairingSession{}, nil, err
	}
	qr, err := qrcode.New(string(data), qrcode.Medium)
	if err != nil {
		_ = store.RemoveTempPairingKey(session.SessionID)
		return pares.TempPairingSession{}, nil, err
	}
	return session, qr, nil
}

// qrSession tracks the pairing key behind the visible QR code.
type qrSession struct {
	store  pares.Store
	id     string
	cancel context.CancelFunc
}

// stop cancels the watcher and removes an unused pairing key.
func (q *qrSession) stop() {
	if q.cancel != nil {
		q.cancel()
		q.cancel = nil
	}
	if q.id != "" {
		_ = q.store.RemoveTempPairingKey(q.id)
		q.id = ""
	}
}

// begin starts watching a freshly created session and returns its context.
func (q *qrSession) begin(parent context.Context, session pares.TempPairingSession) context.Context {
	ctx, cancel := context.WithCancel(parent)
	q.id, q.cancel = session.SessionID, cancel
	return ctx
}

// current reports whether id is still the session shown in the dialog.
func (q *qrSession) current(id string) bool { return q.id == id }

// release stops watching after the session was consumed or expired.
func (q *qrSession) release() {
	if q.cancel != nil {
		q.cancel()
		q.cancel = nil
	}
	q.id = ""
}

type qrEvent struct {
	Paired    bool
	Expired   bool
	Remaining int
}

// watchPairing polls the temporary key until it is consumed, expires, or ctx
// is canceled. The event channel is closed when polling ends.
func watchPairing(ctx context.Context, store pares.Store, session pares.TempPairingSession) <-chan qrEvent {
	events := make(chan qrEvent, 1)
	go func() {
		defer close(events)
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		send := func(event qrEvent) bool {
			select {
			case events <- event:
				return true
			case <-ctx.Done():
				return false
			}
		}
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				present, err := store.HasTempPairingKey(session.SessionID)
				if err == nil && !present {
					send(qrEvent{Paired: true})
					return
				}
				remaining := int(time.Until(session.ExpiresAt).Seconds())
				if remaining <= 0 {
					_ = store.RemoveTempPairingKey(session.SessionID)
					send(qrEvent{Expired: true})
					return
				}
				if !send(qrEvent{Remaining: remaining}) {
					return
				}
			}
		}
	}()
	return events
}

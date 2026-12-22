package core

import (
	"encoding/json"
	"errors"
	"fmt"
)

// Roster is the signed list of member devices. Version N+1 must be signed by
// a member of version N; version 1 is signed by its only device, which a
// joining device pins out of band (QR code).
type Roster struct {
	Version            int            `json:"version"`
	Devices            []Card         `json:"devices"`
	Removed            map[string]int `json:"removed,omitempty"`             // device ID → last accepted segment seq
	RemovedCheckpoints map[string]int `json:"removed_checkpoints,omitempty"` // device ID → last accepted checkpoint seq
	SignedBy           string         `json:"signed_by"`
}

type signedRoster struct {
	Body json.RawMessage `json:"body"`
	Sig  []byte          `json:"sig"`
}

func (r *Roster) member(id string) (Card, bool) {
	for _, c := range r.Devices {
		if c.ID == id {
			return c, true
		}
	}
	return Card{}, false
}

func rosterPath(v int) string { return fmt.Sprintf("roster/%06d.json", v) }

func (r *Roster) seal(d *Device) ([]byte, error) {
	r.SignedBy = d.ID()
	body, err := json.Marshal(r)
	if err != nil {
		return nil, err
	}
	sig, err := d.sign(append([]byte("roster\x00"), body...))
	if err != nil {
		return nil, err
	}
	return json.Marshal(signedRoster{Body: body, Sig: sig}) // not MarshalIndent: it would reformat the signed body
}

// openRoster verifies a roster file against the previous trusted version
// (nil for version 1, which must be signed by pinnedID).
func openRoster(data []byte, prev *Roster, pinnedID string) (*Roster, error) {
	var sr signedRoster
	if err := json.Unmarshal(data, &sr); err != nil {
		return nil, err
	}
	var r Roster
	if err := json.Unmarshal(sr.Body, &r); err != nil {
		return nil, err
	}
	var signer Card
	var ok bool
	if prev == nil {
		if r.Version != 1 || r.SignedBy != pinnedID {
			return nil, errors.New("roster v1 not signed by the pinned device")
		}
		signer, ok = r.member(r.SignedBy)
	} else {
		if r.Version != prev.Version+1 {
			return nil, fmt.Errorf("roster version %d after %d", r.Version, prev.Version)
		}
		signer, ok = prev.member(r.SignedBy)
	}
	if !ok {
		return nil, fmt.Errorf("roster v%d signer %s is not a member", r.Version, r.SignedBy)
	}
	if err := signer.verify(append([]byte("roster\x00"), sr.Body...), sr.Sig); err != nil {
		return nil, fmt.Errorf("roster v%d: %w", r.Version, err)
	}
	for _, c := range r.Devices {
		if cardID(c) != c.ID {
			return nil, fmt.Errorf("roster v%d: card %s does not match its keys", r.Version, c.ID)
		}
	}
	if prev != nil {
		for id, seq := range prev.Removed {
			if r.Removed[id] != seq {
				return nil, fmt.Errorf("roster v%d drops removal of %s", r.Version, id)
			}
		}
		for id, seq := range prev.RemovedCheckpoints {
			if r.RemovedCheckpoints[id] != seq {
				return nil, fmt.Errorf("roster v%d drops checkpoint cutoff of %s", r.Version, id)
			}
		}
	}
	return &r, nil
}

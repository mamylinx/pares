package pares

import (
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
)

func TestValidatePrepare(t *testing.T) {
	before := fileIdentity("before")
	after := fileIdentity("after")
	raw := func(value string) json.RawMessage { return json.RawMessage(`"` + value + `"`) }
	for _, test := range []struct {
		name    string
		req     request
		wantErr bool
	}{
		{name: "write creates with null before", req: request{Action: "write", Before: json.RawMessage("null"), After: &after}},
		{name: "write replaces with before", req: request{Action: "write", Before: raw(before), After: &after}},
		{name: "write needs after", req: request{Action: "write", Before: raw(before)}, wantErr: true},
		{name: "write rejects invalid before", req: request{Action: "write", Before: raw("f:short"), After: &after}, wantErr: true},
		{name: "read needs before", req: request{Action: "read"}, wantErr: true},
		{name: "read accepts before", req: request{Action: "read", Before: raw(before)}},
		{name: "read rejects replacement", req: request{Action: "read", Before: raw(before), After: &after}, wantErr: true},
		{name: "remove rejects replacement", req: request{Action: "remove", Before: raw(before), After: &after}, wantErr: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			got, err := validatePrepare(test.req)
			if test.wantErr {
				if err == nil {
					t.Fatalf("validatePrepare accepted %+v", test.req)
				}
				return
			}
			if err != nil {
				t.Fatalf("validatePrepare failed: %v", err)
			}
			if got != nil && !itemID.MatchString(*got) {
				t.Fatalf("validatePrepare returned an invalid fingerprint %q", *got)
			}
		})
	}
}

func TestNewBatchPaths(t *testing.T) {
	_, _, w := testWorkspace(t)
	id := strings.Repeat("b", 32)
	b, err := w.newBatch(id)
	if err != nil {
		t.Fatal(err)
	}
	if b.path != filepath.Join(w.batches, id) {
		t.Fatalf("batch path = %q", b.path)
	}
	if b.details != filepath.Join(b.path, "operation.json") {
		t.Fatalf("batch details = %q", b.details)
	}
	if b.stage != filepath.Join(b.path, "transfer", "item") {
		t.Fatalf("batch stage = %q", b.stage)
	}
	if b.backup != filepath.Join(w.recovery, id) {
		t.Fatalf("batch backup = %q", b.backup)
	}
	for _, bad := range []string{"", "abc", strings.Repeat("A", 32), id + "0", "../" + id} {
		if _, err := w.newBatch(bad); err == nil {
			t.Fatalf("newBatch accepted %q", bad)
		}
	}
}

func TestProtocolLimits(t *testing.T) {
	// Keep in sync with docs/workspace-protocol.md and WorkspaceFilesystem.kt.
	if maxInventoryDepth != 64 || maxInventoryEntries != 10_000 || maxBatches != 32 {
		t.Fatalf("protocol limits changed: depth=%d entries=%d batches=%d",
			maxInventoryDepth, maxInventoryEntries, maxBatches)
	}
}

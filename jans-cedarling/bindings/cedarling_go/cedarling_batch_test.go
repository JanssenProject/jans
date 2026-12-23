package cedarling_go

import (
	"strings"
	"testing"
)

// unsignedBatchItem returns a BatchItem that mirrors the resource used by the
// single-item unsigned tests.
func unsignedBatchItem() BatchItem {
	return BatchItem{
		Resource: unsignedTestResource(),
		Action:   "Jans::Action::\"UpdateForTestPrincipals\"",
		Context:  nil,
	}
}

func unsignedPrincipal(isOk bool) *EntityData {
	return &EntityData{
		CedarMapping: CedarEntityMapping{
			EntityType: "Jans::TestPrincipal1",
			ID:         "1",
		},
		Payload: map[string]any{"is_ok": isOk},
	}
}

// TestAuthorizeUnsignedBatchOrderedAllow checks N=3 items all Allow when the
// principal satisfies the `is_ok` guard, batch_id is populated, and results
// arity matches item arity.
func TestAuthorizeUnsignedBatchOrderedAllow(t *testing.T) {
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	request := BatchAuthorizeUnsignedRequest{
		Principal: unsignedPrincipal(true),
		Items:     []BatchItem{unsignedBatchItem(), unsignedBatchItem(), unsignedBatchItem()},
	}

	response, err := instance.AuthorizeBatch(request)
	if err != nil {
		t.Fatalf("Batch authorization failed: %v", err)
	}
	if len(response.Results) != 3 {
		t.Fatalf("Expected 3 results, got %d", len(response.Results))
	}
	if response.BatchID == "" {
		t.Error("batch_id should be populated")
	}
	for i, r := range response.Results {
		if !r.IsOk() {
			t.Errorf("item %d expected Ok, got Err: %+v", i, r.Err)
			continue
		}
		if !r.Ok.Decision {
			t.Errorf("item %d should allow, got Deny", i)
		}
	}
}

// TestAuthorizeUnsignedBatchNoPrincipalResidualDenies checks partial evaluation
// on a batch: `principal=nil` with a public action allows, with a
// principal-dependent action fails closed — each in its own item slot.
func TestAuthorizeUnsignedBatchNoPrincipalResidualDenies(t *testing.T) {
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	publicItem := BatchItem{
		Resource: unsignedTestResource(),
		Action:   "Jans::Action::\"OpenPublicIssue\"",
	}
	privateItem := unsignedBatchItem()

	response, err := instance.AuthorizeBatch(BatchAuthorizeUnsignedRequest{
		Principal: nil,
		Items:     []BatchItem{publicItem, privateItem},
	})
	if err != nil {
		t.Fatalf("Batch authorization failed: %v", err)
	}
	if len(response.Results) != 2 {
		t.Fatalf("Expected 2 results, got %d", len(response.Results))
	}
	if !response.Results[0].IsOk() || !response.Results[0].Ok.Decision {
		t.Error("public action must allow under partial eval")
	}
	if !response.Results[1].IsOk() || response.Results[1].Ok.Decision {
		t.Error("principal-dependent action must fail closed")
	}
}

func TestAuthorizeUnsignedBatchEmptyItemsRejected(t *testing.T) {
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	_, err = instance.AuthorizeBatch(BatchAuthorizeUnsignedRequest{
		Principal: unsignedPrincipal(true),
		Items:     []BatchItem{},
	})
	if err == nil {
		t.Fatal("empty items must be rejected")
	}
	if !strings.Contains(strings.ToLower(err.Error()), "empty") {
		t.Errorf("expected error to mention empty items, got: %v", err)
	}
}

// TestAuthorizeMultiIssuerBatchOrdered checks the boundary: N=3 items with a
// shared valid token set, batch_id populated, results arity matches.
func TestAuthorizeMultiIssuerBatchOrdered(t *testing.T) {
	config := getMultiIssuerConfig()
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	makeItem := func() BatchItem {
		return BatchItem{
			Resource: getTestResource(),
			Action:   "Jans::Action::\"Update\"",
			Context:  nil,
		}
	}
	request := BatchAuthorizeMultiIssuerRequest{
		Tokens: []TokenInput{{Mapping: "Jans::Access_Token", Payload: accessToken}},
		Items:  []BatchItem{makeItem(), makeItem(), makeItem()},
	}

	response, err := instance.AuthorizeMultiIssuerBatch(request)
	if err != nil {
		t.Fatalf("Batch authorization failed: %v", err)
	}
	if len(response.Results) != 3 {
		t.Fatalf("Expected 3 results, got %d", len(response.Results))
	}
	if response.BatchID == "" {
		t.Error("batch_id should be populated")
	}
	// Same token+resource+action combo the single-item test uses; every
	// result must Allow. Position-wise iteration also proves ordering.
	for i, r := range response.Results {
		if !r.IsOk() {
			t.Errorf("item %d expected Ok, got Err: %+v", i, r.Err)
			continue
		}
		if !r.Ok.Decision {
			t.Errorf("item %d should allow", i)
		}
	}
}

func TestAuthorizeMultiIssuerBatchEmptyTokensRejected(t *testing.T) {
	config := getMultiIssuerConfig()
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	_, err = instance.AuthorizeMultiIssuerBatch(BatchAuthorizeMultiIssuerRequest{
		Tokens: []TokenInput{},
		Items: []BatchItem{
			{Resource: getTestResource(), Action: "Jans::Action::\"Update\""},
		},
	})
	if err == nil {
		t.Fatal("empty tokens must be rejected")
	}
	if !strings.Contains(strings.ToLower(err.Error()), "empty") {
		t.Errorf("expected error to mention empty tokens, got: %v", err)
	}
}

func TestAuthorizeMultiIssuerBatchEmptyItemsRejected(t *testing.T) {
	config := getMultiIssuerConfig()
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	_, err = instance.AuthorizeMultiIssuerBatch(BatchAuthorizeMultiIssuerRequest{
		Tokens: []TokenInput{{Mapping: "Jans::Access_Token", Payload: accessToken}},
		Items:  []BatchItem{},
	})
	if err == nil {
		t.Fatal("empty items must be rejected")
	}
	if !strings.Contains(strings.ToLower(err.Error()), "empty") {
		t.Errorf("expected error to mention empty items, got: %v", err)
	}
}

// TestAuthorizeUnsignedBatchBadActionSurfacesError checks that a per-item
// malformed action UID surfaces as Err(BatchItemError{ActionParse}) at that
// position and doesn't affect adjacent Ok items.
func TestAuthorizeUnsignedBatchBadActionSurfacesError(t *testing.T) {
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	good := unsignedBatchItem()
	bad := BatchItem{
		Resource: unsignedTestResource(),
		Action:   "this is not a valid uid",
	}

	response, err := instance.AuthorizeBatch(BatchAuthorizeUnsignedRequest{
		Principal: unsignedPrincipal(true),
		Items:     []BatchItem{good, bad, good},
	})
	if err != nil {
		t.Fatalf("batch call failed: %v", err)
	}
	if len(response.Results) != 3 {
		t.Fatalf("expected 3 results, got %d", len(response.Results))
	}
	if !response.Results[0].IsOk() || !response.Results[0].Ok.Decision {
		t.Error("item 0 must be Ok+Allow")
	}
	if response.Results[1].IsOk() {
		t.Fatalf("item 1 must be Err, got Ok: %+v", response.Results[1].Ok)
	}
	if response.Results[1].Err.Variant != "action_parse" {
		t.Errorf("item 1 variant = %q, want action_parse", response.Results[1].Err.Variant)
	}
	if response.Results[1].Err.ItemIndex != 1 {
		t.Errorf("item 1 item_index = %d, want 1", response.Results[1].Err.ItemIndex)
	}
	if !response.Results[2].IsOk() || !response.Results[2].Ok.Decision {
		t.Error("item 2 must be Ok+Allow")
	}
}

// TestAuthorizeBatchMatchesDeprecated checks that AuthorizeBatch and the
// deprecated AuthorizeUnsignedBatch give the same per-item decisions in order.
func TestAuthorizeBatchMatchesDeprecated(t *testing.T) {
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()

	for _, isOk := range []bool{true, false} {
		request := BatchAuthorizeUnsignedRequest{
			Principal: unsignedPrincipal(isOk),
			Items:     []BatchItem{unsignedBatchItem(), unsignedBatchItem()},
		}

		old, err := instance.AuthorizeUnsignedBatch(request) //nolint:staticcheck // checks the deprecated name
		if err != nil {
			t.Fatalf("Deprecated batch failed for is_ok=%v: %v", isOk, err)
		}
		current, err := instance.AuthorizeBatch(request)
		if err != nil {
			t.Fatalf("Batch failed for is_ok=%v: %v", isOk, err)
		}
		if len(old.Results) != 2 || len(current.Results) != 2 {
			t.Fatalf("Expected 2 results each, got %d and %d", len(old.Results), len(current.Results))
		}
		for i := range old.Results {
			if !old.Results[i].IsOk() || !current.Results[i].IsOk() {
				t.Fatalf("item %d expected Ok in both calls for is_ok=%v", i, isOk)
			}
			if old.Results[i].Ok.Decision != isOk {
				t.Errorf("item %d of deprecated batch for is_ok=%v decided %v", i, isOk, old.Results[i].Ok.Decision)
			}
			if old.Results[i].Ok.Decision != current.Results[i].Ok.Decision {
				t.Errorf("item %d: deprecated and new batch disagree for is_ok=%v", i, isOk)
			}
		}
	}
}

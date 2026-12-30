package cedarling_go

import (
	"encoding/json"
	"errors"
	"fmt"
	"runtime"
	"strings"
	"testing"
	"time"
)

const (
	permitAll = `@id("allow") permit(principal, action, resource);`
	forbidAll = `@id("deny") forbid(principal, action, resource);`
)

func compilePolicies(t *testing.T, text string) *CustomPolicies {
	t.Helper()
	policies, err := CompileCustomPolicies("tenant-1", text)
	if err != nil {
		t.Fatalf("policies should compile: %v", err)
	}
	t.Cleanup(policies.Close)
	return policies
}

func unsignedInstance(t *testing.T) *Cedarling {
	t.Helper()
	config, err := loadUnsignedTestConfig()
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	t.Cleanup(instance.ShutDown)
	return instance
}

func unsignedRequest(isOk bool, policies *CustomPolicies) RequestUnsigned {
	return RequestUnsigned{
		Principal:      unsignedPrincipal(isOk),
		Action:         `Jans::Action::"UpdateForTestPrincipals"`,
		Resource:       unsignedTestResource(),
		CustomPolicies: policies,
	}
}

func TestCustomPoliciesHandleIsReusable(t *testing.T) {
	instance := unsignedInstance(t)
	permit := compilePolicies(t, permitAll)

	// Checked while the first compiled policies of the process are live.
	if _, err := instance.Authorize(unsignedRequest(true, &CustomPolicies{})); err == nil {
		t.Error("a zero handle should fail the request, not use the first policies")
	}
	alone, err := instance.Authorize(unsignedRequest(false, nil))
	if err != nil || alone.Decision {
		t.Fatalf("the store alone should deny, got %v, %v", alone.Decision, err)
	}
	for i := 0; i < 2; i++ {
		result, err := instance.Authorize(unsignedRequest(false, permit))
		if err != nil || !result.Decision {
			t.Fatalf("request %d: the custom permit should allow, got %v, %v", i, result.Decision, err)
		}
		if reason := result.Response.Reason(); len(reason) != 1 || reason[0] != "tenant-1/allow" {
			t.Errorf("the custom policy should be the reason, got %v", reason)
		}
	}
}

func TestStoreForbidWinsOverACustomPermit(t *testing.T) {
	config, err := loadTestConfig(func(conf map[string]any) {
		conf["CEDARLING_POLICY_STORE_LOCAL_FN"] = "../../test_files/policy-store_forbid.yaml"
	})
	if err != nil {
		t.Fatalf("Failed to load test config: %v", err)
	}
	instance, err := NewCedarling(config)
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer instance.ShutDown()
	permit := compilePolicies(t, permitAll)

	for _, isOk := range []bool{true, false} {
		result, err := instance.Authorize(unsignedRequest(isOk, permit))
		if err != nil || result.Decision != isOk {
			t.Errorf("the store should forbid only when is_ok is false, got %v, %v for %v",
				result.Decision, err, isOk)
		}
	}
}

func TestCustomForbidDeniesOnEveryAuthorizeMethod(t *testing.T) {
	unsigned := unsignedInstance(t)
	multiIssuer, err := NewCedarling(getMultiIssuerConfig())
	if err != nil {
		t.Fatalf("Failed to create Cedarling instance: %v", err)
	}
	defer multiIssuer.ShutDown()
	tokens := []TokenInput{{Mapping: "Jans::Access_Token", Payload: accessToken}}
	update := `Jans::Action::"Update"`

	methods := map[string]func(*CustomPolicies) (bool, error){
		"Authorize": func(p *CustomPolicies) (bool, error) {
			result, err := unsigned.Authorize(unsignedRequest(true, p))
			return result.Decision, err
		},
		"AuthorizeBatch": func(p *CustomPolicies) (bool, error) {
			response, err := unsigned.AuthorizeBatch(BatchAuthorizeUnsignedRequest{
				Principal:      unsignedPrincipal(true),
				Items:          []BatchItem{unsignedBatchItem()},
				CustomPolicies: p,
			})
			return err == nil && response.Results[0].Ok.Decision, err
		},
		"AuthorizeMultiIssuer": func(p *CustomPolicies) (bool, error) {
			result, err := multiIssuer.AuthorizeMultiIssuer(AuthorizeMultiIssuerRequest{
				Tokens: tokens, Resource: getTestResource(), Action: update, CustomPolicies: p,
			})
			return result.Decision, err
		},
		"AuthorizeMultiIssuerBatch": func(p *CustomPolicies) (bool, error) {
			response, err := multiIssuer.AuthorizeMultiIssuerBatch(BatchAuthorizeMultiIssuerRequest{
				Tokens:         tokens,
				Items:          []BatchItem{{Resource: getTestResource(), Action: update}},
				CustomPolicies: p,
			})
			return err == nil && response.Results[0].Ok.Decision, err
		},
	}
	forbid := compilePolicies(t, forbidAll)
	closed := compilePolicies(t, forbidAll)
	closed.Close()
	closed.Close()

	for name, authorize := range methods {
		if decision, err := authorize(nil); err != nil || !decision {
			t.Errorf("%s: the store alone should allow, got %v, %v", name, decision, err)
		}
		if decision, err := authorize(forbid); err != nil || decision {
			t.Errorf("%s: the custom forbid should deny, got %v, %v", name, decision, err)
		}
		if _, err := authorize(closed); err == nil || !strings.Contains(err.Error(), "custom policies") {
			t.Errorf("%s: a closed handle should fail the request, got %v", name, err)
		}
	}
}

func TestCompileCustomPoliciesErrors(t *testing.T) {
	cases := []struct {
		setID, text string
		want        CompileCustomPoliciesError // Message is a part of the message
	}{
		{"bad id", permitAll, CompileCustomPoliciesError{
			Kind: CustomPoliciesInvalidSetID, SetID: "bad id", Message: "set id"}},
		{"t", "permit(;", CompileCustomPoliciesError{
			Kind: CustomPoliciesParse, Message: "unexpected token"}},
		{"t", "permit(principal, action, resource) when { \"\xff\" == \"\" };", CompileCustomPoliciesError{
			Kind: CustomPoliciesParse, Message: "UTF-8"}},
		{"t", "// nothing", CompileCustomPoliciesError{
			Kind: CustomPoliciesNoPolicies, Message: "no custom policies"}},
		{"t", `@id("x") permit(principal == ?principal, action, resource);`, CompileCustomPoliciesError{
			Kind: CustomPoliciesTemplateNotSupported, PolicyID: "x", Message: "template"}},
		{"t", `@id("a b") permit(principal, action, resource);`, CompileCustomPoliciesError{
			Kind: CustomPoliciesInvalidPolicyID, PolicyID: "a b", Message: "policy id"}},
		{"t", permitAll + permitAll, CompileCustomPoliciesError{
			Kind: CustomPoliciesDuplicatePolicyID, PolicyID: "allow", Message: "more than once"}},
	}
	for _, c := range cases {
		policies, err := CompileCustomPolicies(c.setID, c.text)
		var got *CompileCustomPoliciesError
		if policies != nil || !errors.As(err, &got) {
			t.Errorf("%s: expected a CompileCustomPoliciesError, got %v, %v", c.want.Kind, policies, err)
			continue
		}
		if got.Kind != c.want.Kind || got.SetID != c.want.SetID || got.PolicyID != c.want.PolicyID ||
			!strings.Contains(got.Error(), c.want.Message) {
			t.Errorf("expected %+v, got %+v", c.want, *got)
		}
	}
}

// Several handles, some still in use, as in a host with many tenants.
func TestForgottenCustomPoliciesAreFreed(t *testing.T) {
	instance := unsignedInstance(t)
	var forgotten []uint
	var inUse []*CustomPolicies
	for i := 0; i < 20; i++ {
		policies, err := CompileCustomPolicies("tenant-1", permitAll)
		if err != nil {
			t.Fatalf("policies should compile: %v", err)
		}
		forgotten = append(forgotten, policies.id)
		inUse = append(inUse, compilePolicies(t, permitAll))
	}

	live := len(forgotten)
	for deadline := time.Now().Add(10 * time.Second); live > 0 && time.Now().Before(deadline); {
		runtime.GC()
		time.Sleep(time.Millisecond)
		live = 0
		for _, id := range forgotten {
			if _, err := instance.Authorize(unsignedRequest(true, &CustomPolicies{id: id})); err == nil {
				live++
			}
		}
	}
	if live > 0 {
		t.Errorf("garbage collection should free the policies, %d of %d are left", live, len(forgotten))
	}
	for _, policies := range inUse {
		if _, err := instance.Authorize(unsignedRequest(true, policies)); err != nil {
			t.Fatalf("policies in use should not be freed: %v", err)
		}
	}
}

func TestCustomPoliciesAreNotInTheJSON(t *testing.T) {
	policies := compilePolicies(t, permitAll)
	for _, request := range []any{
		unsignedRequest(true, policies),
		AuthorizeMultiIssuerRequest{Resource: getTestResource(), CustomPolicies: policies},
		BatchAuthorizeUnsignedRequest{CustomPolicies: policies},
		BatchAuthorizeMultiIssuerRequest{CustomPolicies: policies},
	} {
		text, err := json.Marshal(request)
		if err != nil {
			t.Fatalf("%T: marshal failed: %v", request, err)
		}
		if strings.Contains(strings.ToLower(string(text)), "custom") {
			t.Errorf("%T: the handle should not be in the JSON, got %s", request, text)
		}
	}
}

func ExampleCompileCustomPolicies() {
	policies, err := CompileCustomPolicies("tenant-42", "permit(;")
	var compileError *CompileCustomPoliciesError
	if errors.As(err, &compileError) {
		fmt.Println("tenant-42 has invalid policies:", compileError.Kind)
		return
	}
	defer policies.Close()
	// Output: tenant-42 has invalid policies: Parse
}

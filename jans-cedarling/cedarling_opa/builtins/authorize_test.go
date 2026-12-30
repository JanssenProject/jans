package builtins

import (
	"context"
	"reflect"
	"strings"
	"testing"

	"github.com/open-policy-agent/opa/v1/rego"
)

func evalBuiltin(t *testing.T, query string) map[string]any {
	t.Helper()
	rs, err := rego.New(rego.Query("x := " + query)).Eval(context.Background())
	if err != nil {
		t.Fatalf("%s should compile and evaluate: %v", query, err)
	}
	if len(rs) != 1 {
		t.Fatalf("%s should return one result, got %d", query, len(rs))
	}
	out, ok := rs[0].Bindings["x"].(map[string]any)
	if !ok {
		t.Fatalf("%s should return an object, got %#v", query, rs[0].Bindings["x"])
	}
	return out
}

// TestAuthorizeBuiltinsShareImplementation checks that cedarling.opa.authorize
// and the deprecated cedarling.opa.authorize_unsigned are both registered and
// go through the same implementation: with no plugin started, both return the
// same "plugin not initialized" result.
func TestAuthorizeBuiltinsShareImplementation(t *testing.T) {
	Register()

	current := evalBuiltin(t, "cedarling.opa.authorize({})")
	deprecated := evalBuiltin(t, "cedarling.opa.authorize_unsigned({})")

	if !reflect.DeepEqual(current, deprecated) {
		t.Errorf("authorize and authorize_unsigned should return the same result: %#v vs %#v", current, deprecated)
	}
	if current["decision"] != false {
		t.Errorf("decision should be false without a plugin, got %#v", current["decision"])
	}
	errs, ok := current["errors"].([]any)
	if !ok || len(errs) != 1 || !strings.Contains(errs[0].(string), "Cedarling plugin not initialized") {
		t.Errorf("errors should name the missing plugin, got %#v", current["errors"])
	}
}

// TestAuthorizeWithTokensBuiltinIsRegistered checks that
// cedarling.opa.authorize_with_tokens is registered: with no plugin started, it
// returns a "plugin not initialized" result.
func TestAuthorizeWithTokensBuiltinIsRegistered(t *testing.T) {
	Register()

	result := evalBuiltin(t, "cedarling.opa.authorize_with_tokens({})")

	if result["decision"] != false {
		t.Errorf("decision should be false without a plugin, got %#v", result["decision"])
	}
	errs, ok := result["errors"].([]any)
	if !ok || len(errs) != 1 || !strings.Contains(errs[0].(string), "Authorize_with_tokens failed: Cedarling plugin not initialized") {
		t.Errorf("errors should name the call and the missing plugin, got %#v", result["errors"])
	}
}

package builtins

import (
	"fmt"

	"github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go"
	cedarlingopa "github.com/JanssenProject/jans/jans-cedarling/cedarling_opa/plugins/cedarling_opa"
	"github.com/open-policy-agent/opa/v1/ast"
	"github.com/open-policy-agent/opa/v1/rego"
	"github.com/open-policy-agent/opa/v1/types"
)

// authorizeWithTokensBuiltinDecl evaluates a request using tokens from one or
// more issuers.
var authorizeWithTokensBuiltinDecl = &rego.Function{
	Name: "cedarling.opa.authorize_with_tokens",
	Decl: types.NewFunction(
		types.Args(types.A),
		types.A,
	),
}

// authorizeMultiIssuerBuiltinDecl is the old name of
// cedarling.opa.authorize_with_tokens and shares its implementation.
//
// Deprecated since 2.8.0, removed in 2.10.0: use cedarling.opa.authorize_with_tokens
var authorizeMultiIssuerBuiltinDecl = &rego.Function{
	Name: "cedarling.opa.authorize_multi_issuer",
	Decl: types.NewFunction(
		types.Args(types.A),
		types.A,
	),
}

func authorizeWithTokensBuiltinImpl(bctx rego.BuiltinContext, input *ast.Term) (*ast.Term, error) {
	var in cedarling_go.AuthorizeMultiIssuerRequest
	if err := ast.As(input.Value, &in); err != nil {
		return nil, err
	}
	var result cedarling_go.MultiIssuerAuthorizeResult
	err := cedarlingopa.WithCedarlingInstance(func(instance cedarlingopa.Cedarling) error {
		// Stays on AuthorizeMultiIssuer until go.mod pins a cedarling_go version
		// that has AuthorizeWithTokens.
		res, err := instance.AuthorizeMultiIssuer(in)
		if err != nil {
			return err
		}
		result = res
		return nil
	})
	if err != nil {
		return errorAsResult(fmt.Errorf("Authorize_with_tokens failed: %w", err))
	}
	reasons := result.Response.Reason()
	if reasons == nil {
		reasons = []string{}
	}
	errors := result.Response.Errors()
	if errors == nil {
		errors = []string{}
	}
	output := buildAuthzOutput(result.Decision, result.Response.Reason(), result.Response.Errors(), result.RequestID)
	return_value, err := ast.InterfaceToValue(output)
	if err != nil {
		return errorAsResult(fmt.Errorf("Error in converting return value: %w", err))
	}
	return ast.NewTerm(return_value), nil
}

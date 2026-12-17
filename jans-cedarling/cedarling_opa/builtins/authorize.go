package builtins

import (
	"fmt"

	"github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go"
	cedarlingopa "github.com/JanssenProject/jans/jans-cedarling/cedarling_opa/plugins/cedarling_opa"
	"github.com/open-policy-agent/opa/v1/ast"
	"github.com/open-policy-agent/opa/v1/rego"
	"github.com/open-policy-agent/opa/v1/types"
)

// authorizeBuiltinDecl evaluates a request whose principal (optional), action,
// resource and context the caller supplies as entity data.
var authorizeBuiltinDecl = &rego.Function{
	Name: "cedarling.opa.authorize",
	Decl: types.NewFunction(
		types.Args(types.A),
		types.A,
	),
}

// authorizeUnsignedBuiltinDecl is the old name of cedarling.opa.authorize and
// shares its implementation.
//
// Deprecated since 2.8.0, removed in 2.10.0: use cedarling.opa.authorize
var authorizeUnsignedBuiltinDecl = &rego.Function{
	Name: "cedarling.opa.authorize_unsigned",
	Decl: types.NewFunction(
		types.Args(types.A),
		types.A,
	),
}

func authorizeBuiltinImpl(bctx rego.BuiltinContext, input *ast.Term) (*ast.Term, error) {
	var in cedarling_go.RequestUnsigned
	if err := ast.As(input.Value, &in); err != nil {
		return nil, err
	}
	var result cedarling_go.AuthorizeResult
	err := cedarlingopa.WithCedarlingInstance(func(instance cedarlingopa.Cedarling) error {
		// Stays on AuthorizeUnsigned until go.mod pins a cedarling_go that has Authorize.
		res, err := instance.AuthorizeUnsigned(in)
		if err != nil {
			return err
		}
		result = res
		return nil
	})
	if err != nil {
		return errorAsResult(fmt.Errorf("Authorize_unsigned failed: %w", err))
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

package builtins

import (
	"github.com/open-policy-agent/opa/v1/rego"
)

func Register() {
	rego.RegisterBuiltin1(authorizeBuiltinDecl, authorizeBuiltinImpl)
	rego.RegisterBuiltin1(authorizeUnsignedBuiltinDecl, authorizeBuiltinImpl)
	rego.RegisterBuiltin1(authorizeWithTokensBuiltinDecl, authorizeWithTokensBuiltinImpl)
	rego.RegisterBuiltin1(authorizeMultiIssuerBuiltinDecl, authorizeWithTokensBuiltinImpl)
}

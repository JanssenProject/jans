package cedarling_go

import (
	"runtime"
	"unicode/utf8"

	"github.com/JanssenProject/jans/jans-cedarling/bindings/cedarling_go/internal"
)

// CustomPolicies are policies of one tenant or agent, compiled once and added to
// the store's for the requests that carry them. Use the pointer that
// [CompileCustomPolicies] returns, with any number of requests, instances and
// goroutines. A closed handle, or one that was not compiled, fails the request.
type CustomPolicies struct {
	id uint
	// Go packs objects under 16 bytes together, and a neighbor would keep the finalizer from running.
	_ [16]byte
}

// CompileCustomPoliciesErrorKind says why custom policies did not compile.
type CompileCustomPoliciesErrorKind string

const (
	// CustomPoliciesInvalidSetID: the set id is empty or has characters other than
	// alphanumerics, `_`, `-` or `:`. It is in SetID.
	CustomPoliciesInvalidSetID CompileCustomPoliciesErrorKind = "InvalidSetId"
	// CustomPoliciesParse: the text is not valid UTF-8 or Cedar, or an expression in
	// it is nested too deeply.
	CustomPoliciesParse CompileCustomPoliciesErrorKind = "Parse"
	// CustomPoliciesNoPolicies: the text is empty or has only comments.
	CustomPoliciesNoPolicies CompileCustomPoliciesErrorKind = "NoPolicies"
	// CustomPoliciesTemplateNotSupported: the text has a policy template. Its id is in PolicyID.
	CustomPoliciesTemplateNotSupported CompileCustomPoliciesErrorKind = "TemplateNotSupported"
	// CustomPoliciesInvalidPolicyID: a policy id is empty or has characters other than
	// alphanumerics, `_`, `-` or `:`. It is in PolicyID.
	CustomPoliciesInvalidPolicyID CompileCustomPoliciesErrorKind = "InvalidPolicyId"
	// CustomPoliciesDuplicatePolicyID: two policies have the same id. It is in PolicyID.
	CustomPoliciesDuplicatePolicyID CompileCustomPoliciesErrorKind = "DuplicatePolicyId"
	// CustomPoliciesInternal: the library failed, not the policies.
	CustomPoliciesInternal CompileCustomPoliciesErrorKind = "Internal"
)

// CompileCustomPoliciesError is the error of [CompileCustomPolicies]. Get it with [errors.As].
type CompileCustomPoliciesError struct {
	Kind     CompileCustomPoliciesErrorKind
	SetID    string
	PolicyID string
	Message  string
}

func (e *CompileCustomPoliciesError) Error() string {
	return e.Message
}

// CompileCustomPolicies compiles Cedar policy text. It parses the whole text, so
// call it at startup or when a tenant's text changes, not per request. The error
// is a *[CompileCustomPoliciesError].
func CompileCustomPolicies(setID string, policyText string) (*CustomPolicies, error) {
	// The bridge replaces invalid bytes, which would change what a policy says.
	if !utf8.ValidString(policyText) {
		return nil, &CompileCustomPoliciesError{
			Kind:    CustomPoliciesParse,
			Message: "failed to parse the custom policies: the text is not valid UTF-8",
		}
	}
	result := internal.CallCompileCustomPolicies(setID, policyText)
	if result.ErrorKind != "" {
		return nil, &CompileCustomPoliciesError{
			Kind:     CompileCustomPoliciesErrorKind(result.ErrorKind),
			SetID:    result.SetID,
			PolicyID: result.PolicyID,
			Message:  result.Message,
		}
	}
	policies := &CustomPolicies{id: result.ID}
	runtime.SetFinalizer(policies, (*CustomPolicies).Close)
	return policies, nil
}

// Close frees the policies now instead of at garbage collection. Requests already
// running with them are not affected. Closing again does nothing.
func (p *CustomPolicies) Close() {
	if p == nil {
		return
	}
	internal.CallFreeCustomPolicies(p.id)
	runtime.SetFinalizer(p, nil)
}

func (p *CustomPolicies) idOrNil() *uint {
	if p == nil {
		return nil
	}
	return &p.id
}

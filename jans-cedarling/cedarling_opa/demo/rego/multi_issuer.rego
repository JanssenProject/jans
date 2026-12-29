package cedarling_opa


multi_issuer := cedarling.opa.authorize_with_tokens(input)

allow if {
    multi_issuer.decision == true
}

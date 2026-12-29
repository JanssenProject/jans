package cedarling_opa


default allow := false

unsigned := cedarling.opa.authorize(input)

allow if {
    unsigned.decision == true
}

/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.model.trace.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A human identity as an issuer and subject pair
 *
 * @author Yuriy Movchan
 */
@Schema(description = "A human identity as an issuer and subject pair")
@JsonIgnoreProperties(ignoreUnknown = true)
public class TraceIdentityResponse {

	@JsonProperty("issuer")
	@Schema(description = "Issuer of the identity", example = "https://idp.example.org")
	private String issuer;

	@JsonProperty("sub")
	@Schema(description = "Subject at the issuer", example = "7f3c9a")
	private String sub;

	@JsonProperty("sub_masked")
	@JsonInclude(JsonInclude.Include.NON_NULL)
	@Schema(description = "true when sub is a pseudonym (lowercase hex SHA-256) instead of the subject at the issuer; absent otherwise")
	private Boolean subMasked;

	public String getIssuer() {
		return issuer;
	}

	public void setIssuer(String issuer) {
		this.issuer = issuer;
	}

	public String getSub() {
		return sub;
	}

	public void setSub(String sub) {
		this.sub = sub;
	}

	public Boolean getSubMasked() {
		return subMasked;
	}

	public void setSubMasked(Boolean subMasked) {
		this.subMasked = subMasked;
	}

}

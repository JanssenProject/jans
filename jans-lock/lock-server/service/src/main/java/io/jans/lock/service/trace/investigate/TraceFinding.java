/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.lock.service.trace.investigate;

import java.util.Objects;

/**
 * A finding: one link of an item that is not resolved (MVP+1 §7.2). Resolved links produce no
 * finding. Immutable.
 *
 * @author Yuriy Movchan
 */
public final class TraceFinding {

	private final LinkKind link;

	private final LinkStatus status;

	private final LinkReason reason;

	public TraceFinding(LinkKind link, LinkStatus status, LinkReason reason) {
		this.link = Objects.requireNonNull(link, "link");
		this.status = Objects.requireNonNull(status, "status");
		this.reason = Objects.requireNonNull(reason, "reason");
	}

	public LinkKind getLink() {
		return link;
	}

	public LinkStatus getStatus() {
		return status;
	}

	public LinkReason getReason() {
		return reason;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof TraceFinding)) {
			return false;
		}
		TraceFinding other = (TraceFinding) o;
		return link == other.link && status == other.status && reason == other.reason;
	}

	@Override
	public int hashCode() {
		return Objects.hash(link, status, reason);
	}

	@Override
	public String toString() {
		return "TraceFinding [link=" + link + ", status=" + status + ", reason=" + reason + "]";
	}

}

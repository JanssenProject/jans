/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.service.cache;

import io.jans.orm.annotation.*;
import io.jans.orm.model.base.Deletable;
import io.jans.orm.model.base.DeletableEntity;

import java.io.Serializable;
import java.util.Date;

@DataEntry(forceUpdate = true)
@ObjectClass(value = "jansCache")
public class NativePersistenceCacheEntity extends DeletableEntity implements Serializable, Deletable {

    @Expiration
    private Integer ttl;
    @AttributeName(name = "uuid")
    private String id;
    @AttributeName(name = "iat")
    private Date creationDate;
    @BinaryData
    @AttributeName(name = "datBin")
    private byte[] data;

    // Text storage used by non-SQL backends and older SQL entries. ORM handles Base64.
    @BinaryData
    @AttributeName(name = "dat")
    private byte[] legacyData;

	public Integer getTtl() {
		return ttl;
	}

	public void setTtl(Integer ttl) {
		this.ttl = ttl;
	}

	public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public Date getCreationDate() {
        return creationDate;
    }

    public void setCreationDate(Date creationDate) {
        this.creationDate = creationDate;
    }

    public byte[] getData() {
        return data;
    }

    public void setData(byte[] data) {
        this.data = data;
    }

    public byte[] getLegacyData() {
        return legacyData;
    }

    public void setLegacyData(byte[] legacyData) {
        this.legacyData = legacyData;
    }

    @Override
	public String toString() {
		return "NativePersistenceCacheEntity [dn=" + getDn() + ", ttl=" + ttl + ", id=" + id + ", creationDate=" + creationDate + "]";
	}
}

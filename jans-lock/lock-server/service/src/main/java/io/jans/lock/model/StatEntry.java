package io.jans.lock.model;

import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.BinaryData;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.JsonObject;
import io.jans.orm.annotation.ObjectClass;
import io.jans.orm.model.base.BaseEntry;

/**
 * @author Yuriy Movchan Date: 12/02/2024
 */
@DataEntry
@ObjectClass(value = "jansLockStatEntry")
public class StatEntry extends BaseEntry {

	private static final long serialVersionUID = 7349181838267756343L;

	@AttributeName(name = "jansId")
	private String id;

	@AttributeName(name = "jansData")
	private String month;

	@BinaryData
	@AttributeName(name = "datBin")
	private byte[] userHllData;

	@BinaryData
	@AttributeName(name = "dat")
	private byte[] legacyUserHllData;

	@BinaryData
	@AttributeName(name = "clntDatBin")
	private byte[] clientHllData;

	@BinaryData
	@AttributeName(name = "clntDat")
	private byte[] legacyClientHllData;

	@AttributeName(name = "attr")
	@JsonObject
	private Stat stat;

	public String getMonth() {
		return month;
	}

	public void setMonth(String month) {
		this.month = month;
	}

	public String getId() {
		return id;
	}

	public void setId(String id) {
		this.id = id;
	}

	public byte[] getUserHllData() {
		return userHllData;
	}

	public void setUserHllData(byte[] userHllData) {
		this.userHllData = userHllData;
	}

	public byte[] getLegacyUserHllData() {
		return legacyUserHllData;
	}

	public void setLegacyUserHllData(byte[] legacyUserHllData) {
		this.legacyUserHllData = legacyUserHllData;
	}

	public byte[] readUserHllData() {
		return legacyUserHllData != null ? legacyUserHllData : userHllData;
	}

	public void storeUserHllData(byte[] data, boolean sql) {
		setUserHllData(sql ? data : null);
		setLegacyUserHllData(sql ? null : data);
	}

	public byte[] getClientHllData() {
		return clientHllData;
	}

	public void setClientHllData(byte[] clientHllData) {
		this.clientHllData = clientHllData;
	}

	public byte[] getLegacyClientHllData() {
		return legacyClientHllData;
	}

	public void setLegacyClientHllData(byte[] legacyClientHllData) {
		this.legacyClientHllData = legacyClientHllData;
	}

	public byte[] readClientHllData() {
		return legacyClientHllData != null ? legacyClientHllData : clientHllData;
	}

	public void storeClientHllData(byte[] data, boolean sql) {
		setClientHllData(sql ? data : null);
		setLegacyClientHllData(sql ? null : data);
	}

	public Stat getStat() {
		if (stat == null) {
			stat = new Stat();
		}
		return stat;
	}

	public void setStat(Stat stat) {
		this.stat = stat;
	}
}

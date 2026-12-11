package io.jans.model.token;

import io.jans.model.tokenstatus.StatusList;
import io.jans.orm.annotation.AttributeName;
import io.jans.orm.annotation.BinaryData;
import io.jans.orm.annotation.DataEntry;
import io.jans.orm.annotation.ObjectClass;

import java.io.IOException;

/**
 * @author Yuriy Movchan
 * @version 1.0, 06/03/2024
 */
@DataEntry(sortBy = "jansNum")
@ObjectClass(value = "jansStatusIdxPool")
public class StatusIndexPool extends AbstractIndexPool {

	private static final long serialVersionUID = -2122431771066187529L;

    @BinaryData
    @AttributeName(name = "datBin")
    private byte[] binaryData;

    public byte[] getBinaryData() {
        return binaryData;
    }

    public void setBinaryData(byte[] binaryData) {
        this.binaryData = binaryData;
    }

    @Override
    public StatusList readStatusList(int bits) throws IOException {
        StatusList legacy = super.readStatusList(bits);
        return legacy != null || binaryData == null ? legacy : StatusList.fromCompressed(binaryData, bits);
    }
}

package jp.linkserver.yajudrop.data;

import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import jp.linkserver.yajudrop.data.IPdfResult;

oneway interface IPdfPreview {
    void firstPage(in ParcelFileDescriptor input, in SharedMemory pixels, IPdfResult result);
}

package dev.mandel.layer.client.appapi;
import android.os.ParcelFileDescriptor;

interface ILayerAppReply {
    oneway void onResult(String requestId, String responseJson, in ParcelFileDescriptor output);
}

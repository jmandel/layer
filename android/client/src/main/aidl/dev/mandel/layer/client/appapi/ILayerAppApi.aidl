package dev.mandel.layer.client.appapi;
import android.os.ParcelFileDescriptor;
import dev.mandel.layer.client.appapi.ILayerAppReply;

interface ILayerAppApi {
    oneway void describe(String requestId, ILayerAppReply reply);
    oneway void invoke(String requestId, String requestJson, in ParcelFileDescriptor input, ILayerAppReply reply);
    oneway void cancel(String requestId);
}

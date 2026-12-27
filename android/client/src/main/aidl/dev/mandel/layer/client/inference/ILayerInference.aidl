package dev.mandel.layer.client.inference;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import dev.mandel.layer.client.inference.IInferenceCallback;

interface ILayerInference {
    int getProtocolVersion();

    void getCapabilities(IInferenceCallback callback);

    oneway void submit(
        in String requestId,
        in Bundle request,
        in ParcelFileDescriptor[] fds,
        IInferenceCallback callback
    );

    oneway void cancel(in String requestId);

    oneway void reprioritize(in String requestId, long anchorMs);

    oneway void prewarm(in String modelId, in boolean chat);

    oneway void searchCloudModels(
        in Bundle query,
        IInferenceCallback callback
    );

    oneway void setCloudModelOffered(
        in String accountId,
        in String modelId,
        boolean offered,
        IInferenceCallback callback
    );

    oneway void setCloudModelOffer(
        in Bundle offer,
        IInferenceCallback callback
    );
}

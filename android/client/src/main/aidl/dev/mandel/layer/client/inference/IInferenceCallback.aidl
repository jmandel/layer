package dev.mandel.layer.client.inference;

import android.os.Bundle;

oneway interface IInferenceCallback {
    void onEvent(in Bundle event);
}

package dev.mandel.layer.helm;
import android.os.ParcelFileDescriptor;
interface IWatchProbe {
    void evaluate(in ParcelFileDescriptor input, in ParcelFileDescriptor output);
    int pid();
}

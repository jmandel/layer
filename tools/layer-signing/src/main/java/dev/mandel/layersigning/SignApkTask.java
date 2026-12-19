package dev.mandel.layersigning;

import com.android.apksig.ApkSigner;
import com.android.apksig.SigningCertificateLineage;
import com.android.build.api.artifact.ArtifactTransformationRequest;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/** Re-signs each APK of AGP's APK artifact into the output directory. */
public abstract class SignApkTask extends DefaultTask {
    static final String KEYSTORE = "layer-signing.p12";
    static final String PASSWORD = "password";
    static final String LINEAGE = "lineage.bin";
    static final String ALIAS = "layer";
    /**
     * APK Signature Scheme v3 (Android 9, API 28) is the first that carries a
     * lineage. The APKs are v3-only: the new key plus the lineage, rotation
     * from API 28 (v3.0; the apksigner default of 33 would sign the v3.0 block
     * with the old key for API 28-32). So building never needs the old debug
     * key, and every app must have minSdk 28 or higher (v1/v2 would have to be
     * signed by the oldest signer, the debug key).
     */
    static final int ROTATION_MIN_SDK = 28;

    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getInputApks();

    @OutputDirectory
    public abstract DirectoryProperty getOutputApks();

    @Input
    public abstract Property<String> getKeyDir();

    /** The key files, so a new key or lineage re-signs; missing files are reported by the action. */
    @InputFiles
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract ConfigurableFileCollection getKeyFiles();

    @Input
    public abstract Property<Integer> getMinSdk();

    @Internal
    public abstract Property<ArtifactTransformationRequest<SignApkTask>> getTransformationRequest();

    @TaskAction
    public void sign() throws Exception {
        // Nothing stale (e.g. a debug-signed APK) may survive a failed run.
        Path outDir = getOutputApks().get().getAsFile().toPath();
        clear(outDir);
        if (getMinSdk().get() < ROTATION_MIN_SDK) {
            throw new GradleException("minSdk " + getMinSdk().get() + " is below " + ROTATION_MIN_SDK
                    + ": APKs signed with a rotated key need APK Signature Scheme v3 (Android 9). "
                    + "Raise minSdk to " + ROTATION_MIN_SDK + " (docs/signing.md).");
        }
        File dir = new File(getKeyDir().get());
        File keystore = new File(dir, KEYSTORE);
        File password = new File(dir, PASSWORD);
        File lineageFile = new File(dir, LINEAGE);
        for (File f : List.of(keystore, password)) {
            if (!f.isFile()) {
                throw new GradleException("Layer signing key missing: " + f + " not found.\n"
                        + "Layer apps are signed with the layer key, never with the debug key.\n"
                        + "Restore " + dir + " (layer-signing.p12, password[, lineage.bin]) as described in\n"
                        + "docs/signing.md, or point LAYER_SIGNING_DIR at a directory that has them.");
            }
        }

        char[] pw = Files.readString(password.toPath(), StandardCharsets.UTF_8).strip().toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystore)) {
            ks.load(in, pw);
        }
        PrivateKey key = (PrivateKey) ks.getKey(ALIAS, pw);
        X509Certificate cert = (X509Certificate) ks.getCertificate(ALIAS);
        if (key == null || cert == null) {
            throw new GradleException("No key '" + ALIAS + "' in " + keystore);
        }
        SigningCertificateLineage lineage = null;
        if (lineageFile.isFile()) {
            lineage = SigningCertificateLineage.readFromFile(lineageFile);
            List<X509Certificate> chain = lineage.getCertificatesInLineage();
            if (!chain.get(chain.size() - 1).equals(cert)) {
                throw new GradleException(lineageFile + " does not end with the certificate in " + keystore
                        + "; the lineage and the key belong together (docs/signing.md).");
            }
        }
        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(ALIAS, key, List.of(cert)).build();
        SigningCertificateLineage resolvedLineage = lineage;
        int minSdk = getMinSdk().get();

        getTransformationRequest().get().submit(this, artifact -> {
            File src = new File(artifact.getOutputFile());
            String outName = src.getName().endsWith("-unsigned.apk")
                    ? src.getName().substring(0, src.getName().length() - "-unsigned.apk".length()) + ".apk"
                    : src.getName();
            File dst = outDir.resolve(outName).toFile();
            File tmp = outDir.resolve(outName + ".signing").toFile();
            try {
                ApkSigner.Builder builder = new ApkSigner.Builder(List.of(signer))
                        .setInputApk(src)
                        .setOutputApk(tmp)
                        .setMinSdkVersion(minSdk)
                        .setV1SigningEnabled(false)
                        .setV3SigningEnabled(true)
                        .setOtherSignersSignaturesPreserved(false)
                        .setAlignmentPreserved(true)
                        .setDebuggableApkPermitted(true);
                if (resolvedLineage != null) {
                    builder.setSigningCertificateLineage(resolvedLineage)
                            .setMinSdkVersionForRotation(ROTATION_MIN_SDK)
                            .setV2SigningEnabled(false);
                } else {
                    builder.setV2SigningEnabled(true);
                }
                builder.build().sign();
                Files.move(tmp.toPath(), dst.toPath());
            } catch (Exception e) {
                tmp.delete();
                throw new GradleException("Signing " + src + " failed: " + e, e);
            }
            if (resolvedLineage != null) {
                getLogger().lifecycle("Signed {} with the layer key + lineage", dst);
            } else {
                getLogger().lifecycle("Signed {} with the layer key (standalone, no lineage)", dst);
            }
            return dst;
        });
    }

    private static void clear(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                if (!p.equals(dir)) Files.delete(p);
            }
        }
    }
}

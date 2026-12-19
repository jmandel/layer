package dev.mandel.layersigning;

import com.android.build.api.artifact.ArtifactTransformationRequest;
import com.android.build.api.artifact.SingleArtifact;
import com.android.build.api.variant.ApplicationAndroidComponentsExtension;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskProvider;

/**
 * Re-signs every APK variant of an Android application with the layer signing
 * key plus its rotation lineage (old debug key -> layer key). AGP has no
 * lineage support, so this transforms AGP's final APK artifact: assemble*,
 * install* and anything else that consumes the APK get the re-signed file.
 *
 * The key lives outside the repo, in $LAYER_SIGNING_DIR or
 * ~/.config/layer-signing. If it is missing, the build fails; it never falls
 * back to the debug key. See docs/signing.md.
 */
public class LayerSigningPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        boolean[] seen = {false};
        project.getPluginManager().withPlugin("com.android.application", p -> {
            seen[0] = true;
            configure(project);
        });
        project.afterEvaluate(p -> {
            if (!seen[0]) {
                throw new GradleException("dev.mandel.layer-signing must be applied to an Android application module ("
                        + project.getPath() + " has no com.android.application plugin)");
            }
        });
    }

    private static void configure(Project project) {
        boolean unsigned = "true".equalsIgnoreCase(
                project.getProviders().gradleProperty("layer.unsigned").getOrElse("false").trim());
        if (unsigned) {
            project.getLogger().lifecycle(
                    "==================================================================\n"
                    + "UNSIGNED CI BUILD (-Player.unsigned=true) for " + project.getPath() + "\n"
                    + "Skipping Layer v3 signing; resulting APKs are NOT signed.\n"
                    + "==================================================================");
            return;
        }

        Provider<String> keyDir = project.getProviders().environmentVariable("LAYER_SIGNING_DIR")
                .orElse(project.getProviders().systemProperty("user.home").map(h -> h + "/.config/layer-signing"));

        ApplicationAndroidComponentsExtension components =
                project.getExtensions().getByType(ApplicationAndroidComponentsExtension.class);
        components.onVariants(components.selector().all(), variant -> {
            String name = variant.getName();
            TaskProvider<SignApkTask> task = project.getTasks().register(
                    "layerSign" + Character.toUpperCase(name.charAt(0)) + name.substring(1) + "Apk",
                    SignApkTask.class,
                    t -> {
                        t.setGroup("build");
                        t.setDescription("Signs the " + name + " APK with the layer key and lineage (docs/signing.md).");
                        t.getKeyDir().set(keyDir);
                        t.getKeyFiles().from(
                                keyDir.map(d -> d + "/" + SignApkTask.KEYSTORE),
                                keyDir.map(d -> d + "/" + SignApkTask.PASSWORD),
                                keyDir.map(d -> d + "/" + SignApkTask.LINEAGE));
                        t.getMinSdk().set(variant.getMinSdk().getApiLevel());
                    });
            ArtifactTransformationRequest<SignApkTask> request = variant.getArtifacts().use(task)
                    .wiredWithDirectories(SignApkTask::getInputApks, SignApkTask::getOutputApks)
                    .toTransformMany(SingleArtifact.APK.INSTANCE);
            task.configure(t -> t.getTransformationRequest().set(request));
        });
    }
}

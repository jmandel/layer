package dev.mandel.composeguard;

import com.android.build.api.artifact.ScopedArtifact;
import com.android.build.api.variant.AndroidComponentsExtension;
import com.android.build.api.variant.ScopedArtifacts;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskProvider;

/**
 * Registers a pre-R8 ASM bytecode check on every Android variant of a Compose module
 * rejecting capturing local function references (::localFn) inside @Composable code.
 */
public class ComposeGuardPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        project.getPluginManager().withPlugin("org.jetbrains.kotlin.plugin.compose", p -> {
            Runnable wire = () -> configure(project);
            project.getPluginManager().withPlugin("com.android.application", a -> wire.run());
            project.getPluginManager().withPlugin("com.android.library", l -> wire.run());
        });
    }

    private static void configure(Project project) {
        AndroidComponentsExtension<?, ?, ?> components =
                project.getExtensions().getByType(AndroidComponentsExtension.class);
        components.onVariants(components.selector().all(), variant -> {
            String variantName = variant.getName();
            String cap = Character.toUpperCase(variantName.charAt(0)) + variantName.substring(1);
            String taskName = "check" + cap + "ComposeReferences";
            TaskProvider<CheckComposeReferencesTask> task = project.getTasks().register(
                    taskName,
                    CheckComposeReferencesTask.class,
                    t -> {
                        t.setGroup("verification");
                        t.setDescription("Checks " + variantName + " Compose bytecode for capturing ::localFn references.");
                        t.getReportFile().set(project.getLayout().getBuildDirectory()
                                .file("reports/compose-guard/" + variantName + ".txt"));
                    });
            variant.getArtifacts()
                    .forScope(ScopedArtifacts.Scope.PROJECT)
                    .use(task)
                    .toGet(ScopedArtifact.CLASSES.INSTANCE,
                            CheckComposeReferencesTask::getJars,
                            CheckComposeReferencesTask::getDirs);

            if ("debug".equals(variantName)) {
                project.getTasks().matching(t -> "check".equals(t.getName()) || "testDebugUnitTest".equals(t.getName()))
                        .configureEach(t -> t.dependsOn(task));
            }
        });
    }
}

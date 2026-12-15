package com.onurkat.reclazztest.batch;

import de.hybris.platform.task.TaskModel;
import de.hybris.platform.task.TaskRunner;
import de.hybris.platform.task.TaskService;
import de.hybris.platform.core.model.user.TitleModel;
import de.hybris.platform.servicelayer.model.ModelService;
import java.util.Locale;

public class TaskChoiceProbe implements TaskRunner<TaskModel> {
    private final ModelService models;
    public TaskChoiceProbe(ModelService models) { this.models = models; }

    protected void record(TaskModel task, String value) {
        if (!(task.getContextItem() instanceof TitleModel marker) || !marker.getCode().startsWith("reclazz-task-study-"))
            throw new IllegalArgumentException("Expected a synthetic marker");
        marker.setName(task.getPk() + "/" + value, Locale.ENGLISH);
        models.save(marker);
    }
    public void run(TaskService service, TaskModel task) { record(task, "version-A"); }
    public void handleError(TaskService service, TaskModel task, Throwable failure) { record(task, "runner-error"); }
}

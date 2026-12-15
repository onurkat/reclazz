package com.onurkat.reclazztest.batch;

import de.hybris.platform.task.TaskModel;
import de.hybris.platform.task.TaskService;
import de.hybris.platform.servicelayer.model.ModelService;

public class TaskControlProbe extends TaskChoiceProbe {
    public TaskControlProbe(ModelService models) { super(models); }
    @Override public void run(TaskService service, TaskModel task) { record(task, "stable"); }
}

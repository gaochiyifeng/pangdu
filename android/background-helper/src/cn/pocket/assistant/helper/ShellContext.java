/*
 * Adapted from Mika ShellContext.kt at f35ee9e75070cdc9617c5020230c30eef69029c3.
 * Copyright 2026 wangzan101
 * Portions adapted from scrcpy: Copyright (C) 2018 Genymobile;
 * Copyright (C) 2018-2024 Romain Vimont.
 * Licensed under the Apache License, Version 2.0. See LICENSE and NOTICE.
 * Pangdu changes: Java standalone helper, no root mode or package impersonation other than shell.
 */
package cn.pocket.assistant.helper;

import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

final class ShellContext extends ContextWrapper {
    private ShellContext(Context base) { super(base); }
    @Override public String getPackageName() { return "com.android.shell"; }
    @Override public String getOpPackageName() { return "com.android.shell"; }
    @Override public Context getApplicationContext() { return this; }
    @Override public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
    }
    static Context create() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) {
            Constructor<?> constructor = activityThread.getDeclaredConstructor(); constructor.setAccessible(true);
            thread = constructor.newInstance();
            field(activityThread, "sCurrentActivityThread").set(null, thread);
            field(activityThread, "mSystemThread").setBoolean(thread, true);
            try {
                Class<?> controller = Class.forName("android.app.ConfigurationController");
                Constructor<?> ctor = controller.getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")); ctor.setAccessible(true);
                field(activityThread, "mConfigurationController").set(thread, ctor.newInstance(thread));
            } catch (ReflectiveOperationException ignored) { }
            Class<?> dataClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> dataCtor = dataClass.getDeclaredConstructor(); dataCtor.setAccessible(true);
            Object data = dataCtor.newInstance();
            ApplicationInfo info = new ApplicationInfo(); info.packageName = "com.android.shell";
            field(dataClass, "appInfo").set(data, info);
            field(activityThread, "mBoundApplication").set(thread, data);
        }
        Context system = (Context) activityThread.getDeclaredMethod("getSystemContext").invoke(thread);
        Context context = new ShellContext(system);
        if (field(activityThread, "mInitialApplication").get(thread) == null)
            field(activityThread, "mInitialApplication").set(thread, Instrumentation.newApplication(Application.class, context));
        return context;
    }
    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); return field;
    }
}

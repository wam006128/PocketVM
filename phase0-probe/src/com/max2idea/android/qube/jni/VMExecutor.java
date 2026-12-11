package com.max2idea.android.qube.jni;

/** Matches the exported JNI entry in QubeVM's libqube.so. */
public final class VMExecutor {
    public native String start(String storageDirectory, String baseDirectory,
        String libraryName, String libraryPath, Object[] arguments);
}

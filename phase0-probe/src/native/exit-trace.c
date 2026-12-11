#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <unwind.h>

static _Unwind_Reason_Code log_frame(struct _Unwind_Context *context, void *argument)
{
    unsigned int *frames = argument;
    if ((*frames)++ >= 24) {
        return _URC_END_OF_STACK;
    }

    uintptr_t pc = _Unwind_GetIP(context);
    Dl_info info;
    if (pc && dladdr((void *) (pc - 1), &info) && info.dli_fname) {
        const char *basename = strrchr(info.dli_fname, '/');
        basename = basename ? basename + 1 : info.dli_fname;
        dprintf(STDERR_FILENO, "%s +0x%lx %s\n", basename,
            (unsigned long) (pc - 1 - (uintptr_t) info.dli_fbase),
            info.dli_sname ? info.dli_sname : "");
    }
    return _URC_NO_REASON;
}

static void log_native_exit(void)
{
    unsigned int frames = 0;
    dprintf(STDERR_FILENO, "Native exit from PocketVM probe process\n");
    _Unwind_Backtrace(log_frame, &frames);
}

JNIEXPORT jint JNICALL Java_dev_pocketvm_phase0_EngineProbeService_installExitTrace(
    JNIEnv *environment, jclass service)
{
    (void) environment;
    (void) service;
    return atexit(log_native_exit);
}

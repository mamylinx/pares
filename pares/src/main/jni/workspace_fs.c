#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jint JNICALL
Java_com_pares_app_workspace_WorkspaceFilesystem_renameNoReplace(
    JNIEnv *env, jobject self, jbyteArray source, jbyteArray destination
) {
    (void)self;
    jbyte *from = (*env)->GetByteArrayElements(env, source, NULL);
    if (from == NULL) return ENOMEM;
    jbyte *to = (*env)->GetByteArrayElements(env, destination, NULL);
    if (to == NULL) {
        (*env)->ReleaseByteArrayElements(env, source, from, JNI_ABORT);
        return ENOMEM;
    }

    const unsigned int no_replace = 1;
    long result = syscall(SYS_renameat2, AT_FDCWD, from, AT_FDCWD, to, no_replace);
    int error = result == 0 ? 0 : errno;
    (*env)->ReleaseByteArrayElements(env, destination, to, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, source, from, JNI_ABORT);
    return error;
}

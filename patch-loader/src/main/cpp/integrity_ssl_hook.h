#pragma once

#include <jni.h>

namespace lspd {

    void InstallIntegritySslHook();
    void RegisterIntegrityHook(JNIEnv *env);

}  // namespace lspd

#include "common.h"
#include "ganesh/gl/GrGLAssembleInterface.h"
#include "ganesh/gl/GrGLInterface.h"

SKIKO_EXPORT KNativePointer org_jetbrains_skia_GLAssembledInterface__1nCreateFromNativePointers
  (KNativePointer ctxPtr, KNativePointer fPtr) {
    void* ctx = reinterpret_cast<void*>(ctxPtr);
    GrGLGetProc f = reinterpret_cast<GrGLGetProc>(fPtr);
    sk_sp<const GrGLInterface> interface = GrGLMakeAssembledInterface(ctx, f);
    return reinterpret_cast<KNativePointer>(const_cast<GrGLInterface*>(interface.release()));
}

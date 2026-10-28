// The same first 32 bytes remain available as readiness texels for compatibility.
// Uniform camera data uses the constant-buffer path instead of texture instructions per vertex/fragment.
#ifdef LOD_CAMERA_UNIFORM
layout(std140) uniform LodCamera { uvec4 LodCameraBits; uvec4 LodCameraOptions; };
uvec4 lodCameraBits() { return LodCameraBits; }
uvec4 lodCameraOptions() { return LodCameraOptions; }
#else
uvec4 lodCameraBits() { return texelFetch(SectionReadiness, 0); }
uvec4 lodCameraOptions() { return texelFetch(SectionReadiness, 1); }
#endif

#version 330
#extension GL_ARB_separate_shader_objects : require
#if defined(LOD_EARLY_Z_SOLID) || defined(LOD_EARLY_Z_CLASSIC)
#extension GL_ARB_shader_image_load_store : enable
#endif
#include <farfield:lod_surface.glsl>

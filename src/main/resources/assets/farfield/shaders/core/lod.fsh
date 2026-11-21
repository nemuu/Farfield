#version 330
#extension GL_ARB_separate_shader_objects : require
#ifdef LOD_EARLY_Z_SOLID
#extension GL_ARB_shader_image_load_store : enable
#endif
#include <farfield:lod_surface.glsl>

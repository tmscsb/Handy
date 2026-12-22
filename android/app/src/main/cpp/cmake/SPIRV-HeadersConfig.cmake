# ggml looks for an installed SPIRV-Headers package. All it uses are the headers.
if(NOT TARGET SPIRV-Headers::SPIRV-Headers)
    add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)
    set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES
        INTERFACE_INCLUDE_DIRECTORIES ${GPU_HEADERS}/SPIRV-Headers/include)
endif()

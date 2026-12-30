# Local Agent fork. Only build dependencies of the embedded server.
llama_add_compile_flags()
add_subdirectory(mtmd)
add_subdirectory(omni)

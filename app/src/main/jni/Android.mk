LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := pp_sync_fs
LOCAL_SRC_FILES := workspace_fs.c
include $(BUILD_SHARED_LIBRARY)

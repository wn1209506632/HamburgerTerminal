LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)

LOCAL_MODULE    := hamburger_native
LOCAL_SRC_FILES := ../cpp/native_file_scanner.cpp
LOCAL_LDLIBS    := -llog

include $(BUILD_SHARED_LIBRARY)

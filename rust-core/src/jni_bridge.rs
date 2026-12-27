//! JNI bridge exposing `vsluh_core` to Kotlin (`com.vsluh.app.RustCore`).

#![cfg(feature = "android")]

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jfloat, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;

use crate::dsp::{self, DspConfig, DspPreset};
use crate::stress_dict::{StressDictionary, StressOutputMode};

struct NativeHandle {
    dict: Option<StressDictionary>,
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeCreate(
    env: JNIEnv,
    _class: JClass,
    dict_bytes: JByteArray,
) -> jlong {
    let bytes = env.convert_byte_array(dict_bytes).unwrap_or_default();
    let dict = StressDictionary::from_bytes(bytes);
    let handle = Box::new(NativeHandle { dict });
    Box::into_raw(handle) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) {
    if ptr != 0 {
        unsafe {
            let _ = Box::from_raw(ptr as *mut NativeHandle);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeDictEntryCount(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) -> jint {
    if ptr == 0 {
        return 0;
    }
    let handle = unsafe { &*(ptr as *const NativeHandle) };
    handle.dict.as_ref().map(|d| d.entry_count() as jint).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeLookupWord(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    word: JString,
) -> jint {
    if ptr == 0 {
        return -1;
    }
    let w: String = env.get_string(&word).map(Into::into).unwrap_or_default();
    let handle = unsafe { &*(ptr as *const NativeHandle) };
    match handle.dict.as_ref().and_then(|d| d.lookup(&w)) {
        Some((vowel_idx, is_yo)) => (vowel_idx as jint) | if is_yo { 0x80 } else { 0 },
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeAnnotateText(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    text: JString,
    mode: jint,
    apply_yo: jboolean,
) -> jstring {
    let input: String = env.get_string(&text).map(Into::into).unwrap_or_default();
    let out = if ptr != 0 {
        let handle = unsafe { &*(ptr as *const NativeHandle) };
        if let Some(dict) = handle.dict.as_ref() {
            dict.annotate_text(&input, StressOutputMode::from_i32(mode), apply_yo == JNI_TRUE)
        } else {
            input
        }
    } else {
        input
    };
    env.new_string(out)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_vsluh_app_RustCore_nativeMasterTrack(
    mut env: JNIEnv,
    _class: JClass,
    segments_spec: JString,
    output_path: JString,
    preset: jint,
    reverb_mix: jfloat,
    trim_silence: jboolean,
) -> jstring {
    let spec: String = env.get_string(&segments_spec).map(Into::into).unwrap_or_default();
    let out_path: String = env.get_string(&output_path).map(Into::into).unwrap_or_default();
    let segments = dsp::parse_segments_spec(&spec);

    let cfg = DspConfig {
        preset: DspPreset::from_i32(preset),
        reverb_mix,
        trim_silence: trim_silence == JNI_TRUE,
    };

    let json = match dsp::stitch_and_master_wav(&segments, &out_path, cfg) {
        Ok(res) => dsp::format_master_result_json(&res),
        Err(_) => String::new(),
    };
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

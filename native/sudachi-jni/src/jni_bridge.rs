//! JNI entry points for `app.gaku.dictionary.sudachi.SudachiNative`.
//! Errors surface as `java.lang.IllegalStateException`; built with `panic = "abort"` so all inputs are validated explicitly.

use std::path::PathBuf;

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE};
use jni::JNIEnv;

use crate::{encode, merge, Engine};

fn throw(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", msg);
}

fn opt_path(env: &mut JNIEnv, s: &JString) -> Option<PathBuf> {
    if s.is_null() { return None; }
    let p: String = env.get_string(s).ok()?.into();
    if p.is_empty() { None } else { Some(PathBuf::from(p)) }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_open(
    mut env: JNIEnv, _cls: JClass, config: JString, resources: JString, dic: JString,
) -> jlong {
    let config = opt_path(&mut env, &config);
    let resources = opt_path(&mut env, &resources);
    let Some(dic) = opt_path(&mut env, &dic) else { throw(&mut env, "no dictionary path"); return 0 };
    match Engine::open(config, resources, dic) {
        Ok(engine) => Box::into_raw(Box::new(engine)) as jlong,
        Err(e) => { throw(&mut env, &e); 0 }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_openFd(
    mut env: JNIEnv, _cls: JClass, config: JString, resources: JString, fd: jint, offset: jlong, length: jlong,
) -> jlong {
    let config = opt_path(&mut env, &config);
    let resources = opt_path(&mut env, &resources);
    if fd < 0 || offset < 0 || length <= 0 {
        throw(&mut env, "invalid fd, offset, or length");
        return 0;
    }
    match Engine::open_fd(config, resources, fd, offset as u64, length as usize) {
        Ok(engine) => Box::into_raw(Box::new(engine)) as jlong,
        Err(e) => { throw(&mut env, &e); 0 }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_tokenize(
    mut env: JNIEnv, _cls: JClass, handle: jlong, text: JString, mode: jint, merged: jboolean,
) -> jstring {
    if handle == 0 { throw(&mut env, "closed"); return std::ptr::null_mut(); }
    if text.is_null() { throw(&mut env, "null text"); return std::ptr::null_mut(); }
    // SAFETY: handle comes from open()/openFd() and the Kotlin side never calls tokenize after close (guarded by a lock).
    let engine = unsafe { &*(handle as *const Engine) };
    let text: String = match env.get_string(&text) {
        Ok(s) => s.into(),
        Err(_) => { throw(&mut env, "bad text"); return std::ptr::null_mut(); }
    };
    let mode = char::from_u32(mode as u32).unwrap_or('B');
    match engine.tokenize(&text, mode) {
        Ok(tokens) => {
            let encoded = encode(&if merged != JNI_FALSE { merge(tokens) } else { tokens });
            match env.new_string(encoded) {
                Ok(js) => js.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        }
        Err(e) => { throw(&mut env, &e); std::ptr::null_mut() }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_close(_env: JNIEnv, _cls: JClass, handle: jlong) {
    if handle != 0 {
        // SAFETY: handle was produced by Box::into_raw in open()/openFd() and is closed once.
        drop(unsafe { Box::from_raw(handle as *mut Engine) });
    }
}

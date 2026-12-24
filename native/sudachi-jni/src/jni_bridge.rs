//! JNI entry points for `app.gaku.dictionary.sudachi.SudachiNative`.
//! Errors surface as `java.lang.IllegalStateException`; panics are caught so they never unwind into the JVM.

use std::panic::{catch_unwind, AssertUnwindSafe};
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
    match catch_unwind(|| Engine::open(config, resources, dic)) {
        Ok(Ok(engine)) => Box::into_raw(Box::new(engine)) as jlong,
        Ok(Err(e)) => { throw(&mut env, &e); 0 }
        Err(_) => { throw(&mut env, "sudachi panicked while loading"); 0 }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_tokenize(
    mut env: JNIEnv, _cls: JClass, handle: jlong, text: JString, mode: jint, merged: jboolean,
) -> jstring {
    if handle == 0 { throw(&mut env, "closed"); return std::ptr::null_mut(); }
    // SAFETY: handle comes from open() and the Kotlin side never calls tokenize after close (guarded by a lock).
    let engine = unsafe { &*(handle as *const Engine) };
    let text: String = match env.get_string(&text) { Ok(s) => s.into(), Err(_) => { throw(&mut env, "bad text"); return std::ptr::null_mut(); } };
    let mode = char::from_u32(mode as u32).unwrap_or('B');
    let r = catch_unwind(AssertUnwindSafe(|| {
        engine.tokenize(&text, mode).map(|t| encode(&if merged != JNI_FALSE { merge(t) } else { t }))
    }));
    match r {
        Ok(Ok(s)) => match env.new_string(s) { Ok(js) => js.into_raw(), Err(_) => std::ptr::null_mut() },
        Ok(Err(e)) => { throw(&mut env, &e); std::ptr::null_mut() }
        Err(_) => { throw(&mut env, "sudachi panicked while tokenizing"); std::ptr::null_mut() }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_gaku_dictionary_sudachi_SudachiNative_close(_env: JNIEnv, _cls: JClass, handle: jlong) {
    if handle != 0 {
        // SAFETY: handle was produced by Box::into_raw in open() and is closed once.
        drop(unsafe { Box::from_raw(handle as *mut Engine) });
    }
}

//! JNI bridge for the dedicated app-only QUIC stream. All open/send/read
//! functions block the calling Java thread; Android must use worker threads.
use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jlong};
use jni::JNIEnv;
use lktunnel::app_stream::{AppStream, MAX_APP_FRAME};

static APP_REG: jni_shared::RegistryHandle<AppStream> =
    jni_shared::once_cell::sync::Lazy::new(jni_shared::HandleRegistry::new);

fn throw(env: &mut JNIEnv<'_>, message: &str) { let _ = env.throw_new("java/io/IOException", message); }

#[no_mangle]
pub extern "system" fn Java_ai_bale_chess_android_NativeAppStream_nativeOpen(
    mut env: JNIEnv<'_>, _class: JClass<'_>, tunnel_handle: jlong, timeout_ms: jlong,
) -> jlong {
    let Some(tunnel) = crate::tunnel::REG.lookup(tunnel_handle as u64) else {
        throw(&mut env,"invalid tunnel handle"); return 0;
    };
    if timeout_ms <= 0 || timeout_ms > 120_000 { throw(&mut env,"invalid timeout"); return 0; }
    match lktunnel::runtime().block_on(tunnel.open_app_stream(std::time::Duration::from_millis(timeout_ms as u64))) {
        Ok(stream) => APP_REG.insert(stream) as jlong,
        Err(_) => { throw(&mut env,"could not open application stream"); 0 }
    }
}

#[no_mangle]
pub extern "system" fn Java_ai_bale_chess_android_NativeAppStream_nativeSend<'local>(
    mut env: JNIEnv<'local>, _class: JClass<'local>, handle: jlong, payload: JByteArray<'local>,
) {
    let Some(stream) = APP_REG.lookup(handle as u64) else { throw(&mut env,"stream closed"); return; };
    let len = match env.get_array_length(&payload) { Ok(n) if n > 0 && (n as usize) <= MAX_APP_FRAME => n, _ => {throw(&mut env,"invalid frame length");return;} };
    let bytes = match env.convert_byte_array(&payload) { Ok(b) if b.len() == len as usize => b, _ => {throw(&mut env,"could not read frame");return;} };
    if lktunnel::runtime().block_on(stream.send(&bytes)).is_err() { throw(&mut env,"application stream send failed"); }
}

#[no_mangle]
pub extern "system" fn Java_ai_bale_chess_android_NativeAppStream_nativeReceive<'local>(
    mut env: JNIEnv<'local>, _class: JClass<'local>, handle: jlong,
) -> jbyteArray {
    let Some(stream) = APP_REG.lookup(handle as u64) else { throw(&mut env,"stream closed"); return std::ptr::null_mut(); };
    match lktunnel::runtime().block_on(stream.recv()) {
        Ok(bytes) => match env.byte_array_from_slice(&bytes) {
            Ok(array) => array.into_raw(),
            Err(_) => {throw(&mut env,"could not allocate frame");std::ptr::null_mut()}
        },
        Err(_) => {throw(&mut env,"application stream read failed");std::ptr::null_mut()}
    }
}

#[no_mangle]
pub extern "system" fn Java_ai_bale_chess_android_NativeAppStream_nativeClose(
    _env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong,
) {
    if let Some(stream) = APP_REG.remove_and_take(handle as u64) { stream.close(); }
}

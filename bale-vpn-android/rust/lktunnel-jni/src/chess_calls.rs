//! Narrow chess call cancellation bridge; it delegates to the existing
//! signaling RPC and manager, and never changes the VPN transport modes.
use jni::objects::{JClass, JString};
use jni::sys::jlong;
use jni::JNIEnv;

#[no_mangle]
pub extern "system" fn Java_ai_bale_chess_android_NativeCallPort_nativeDiscard(
    mut env: JNIEnv<'_>, _class: JClass<'_>, signaling: jlong, client_manager: jlong, peer: JString<'_>,
) {
    let peer: String = match env.get_string(&peer) { Ok(s) => s.into(), Err(_) => return };
    if let Some(manager) = crate::manager::CLIENT_REG.lookup(client_manager as u64) {
        manager.disconnect_peer(&peer);
    }
    if let Some(signaling) = crate::signaling::REG.lookup(signaling as u64) {
        lktunnel::runtime().spawn(async move { signaling.discard_peer(&peer).await; });
    }
}

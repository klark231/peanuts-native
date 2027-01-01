//! JNI over the Yuzu-family room client (room.rs, from gu-native). Java polls for what arrived.
#![allow(dead_code)]
mod room;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::collections::VecDeque;
use std::sync::Mutex;

static EVENTS: Mutex<VecDeque<Vec<u8>>> = Mutex::new(VecDeque::new());

fn push(e: Vec<u8>) {
    let mut q = EVENTS.lock().unwrap();
    if q.len() < 1024 {
        q.push_back(e);
    }
}

unsafe fn bytes<'a>(p: *const u8, n: u32) -> &'a [u8] {
    if p.is_null() || n == 0 { &[] } else { std::slice::from_raw_parts(p, n as usize) }
}

extern "C" fn on_ldn(ty: u8, lip: *const u8, _rip: *const u8, bc: bool, data: *const u8, len: u32) {
    let mut e = vec![0u8, ty];
    e.extend_from_slice(unsafe { bytes(lip, 4) });
    e.push(bc as u8);
    e.extend_from_slice(unsafe { bytes(data, len) });
    push(e);
}

extern "C" fn on_proxy(sip: *const u8, sport: u16, dip: *const u8, dport: u16, proto: u8, bc: bool, data: *const u8, len: u32) {
    let mut e = vec![1u8];
    e.extend_from_slice(unsafe { bytes(sip, 4) });
    e.extend_from_slice(&sport.to_be_bytes());
    e.extend_from_slice(unsafe { bytes(dip, 4) });
    e.extend_from_slice(&dport.to_be_bytes());
    e.push(proto);
    e.push(bc as u8);
    e.extend_from_slice(unsafe { bytes(data, len) });
    push(e);
}

extern "C" fn on_lost() {
    push(vec![2]);
}

fn push_chat(nick: &str, message: &str) {
    let mut e = vec![3u8];
    e.extend_from_slice(format!("{}: {}", nick, message).as_bytes());
    push(e);
}

fn text(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn ip(v: jint) -> [u8; 4] {
    (v as u32).to_be_bytes()
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_sendChat<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, message: JString<'a>) {
    let message = text(&mut env, &message);
    room::send_chat(&message);
}

/// "ok a.b.c.d" or the reason the room refused
#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_join<'a>(
    mut env: JNIEnv<'a>, _c: JClass<'a>, server: JString<'a>, nick: JString<'a>, password: JString<'a>, game: JString<'a>, title: jlong,
) -> JString<'a> {
    let (server, nick, password) = (text(&mut env, &server), text(&mut env, &nick), text(&mut env, &password));
    *room::GAME.lock().unwrap() = (text(&mut env, &game), title as u64);
    room::set_hooks(room::RoomHooks { ldn: Some(on_ldn), proxy: Some(on_proxy), lost: Some(on_lost), members: None });
    EVENTS.lock().unwrap().clear();
    let answer = match room::join_any_name(&server, &room::room_nick(&nick), &password) {
        Ok(a) => format!("ok {}.{}.{}.{}", a[0], a[1], a[2], a[3]),
        Err(e) => e,
    };
    env.new_string(answer).unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_leave(_env: JNIEnv, _c: JClass) {
    room::leave();
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_sendLdn<'a>(
    env: JNIEnv<'a>, _c: JClass<'a>, ty: jint, rip: jint, bc: jboolean, data: JByteArray<'a>,
) {
    let d = env.convert_byte_array(&data).unwrap_or_default();
    room::send_ldn(ty as u8, room::own_ip(), ip(rip), bc != 0, &d);
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_sendProxy<'a>(
    env: JNIEnv<'a>, _c: JClass<'a>, sport: jint, dip: jint, dport: jint, bc: jboolean, data: JByteArray<'a>,
) {
    let d = env.convert_byte_array(&data).unwrap_or_default();
    room::send_proxy(room::own_ip(), sport as u16, ip(dip), dport as u16, 4, bc != 0, &d);
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_sendProxyFrom<'a>(
    env: JNIEnv<'a>, _c: JClass<'a>, sip: jint, sport: jint, dip: jint, dport: jint, data: JByteArray<'a>,
) {
    let d = env.convert_byte_array(&data).unwrap_or_default();
    room::send_proxy(ip(sip), sport as u16, ip(dip), dport as u16, 4, false, &d);
}

#[no_mangle]
pub extern "system" fn Java_dev_peanuts_hub_RoomNative_poll<'a>(env: JNIEnv<'a>, _c: JClass<'a>) -> JByteArray<'a> {
    match EVENTS.lock().unwrap().pop_front() {
        Some(e) => env.byte_array_from_slice(&e).unwrap_or_default(),
        None => JByteArray::default(),
    }
}

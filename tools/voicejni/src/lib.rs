//! JNI-обёртка над tinyasr для приложения msklad.
//!
//! Котлин-класс `ru.msklad.scanner.voice.TinyAsrNative` (object) объявляет `external`-методы,
//! имена символов JNI — `Java_ru_msklad_scanner_voice_TinyAsrNative_<метод>`.
//! Второй аргумент — `this` объекта Kotlin (`JObject`).
//!
//! Модель загружается один раз (`nativeLoad`), дескриптор живёт в процессе.
//! `nativeTranscribe` не потокобезопасен на один дескриптор: Котлин-обёртка `VoiceEngine`
//! сериализует вызовы мьютексом.

use jni::objects::{JFloatArray, JObject, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;

/// Языки, между которыми выбирает распознаватель: русский — основной, английский — отдельные слова.
const LANGS: &[&str] = &["ru", "en"];

struct Engine {
    models: tinyasr::Models,
}

fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/io/IOException", message);
}

/// Версия библиотеки tinyasr (API и формат читаемых моделей).
#[no_mangle]
pub extern "system" fn Java_ru_msklad_scanner_voice_TinyAsrNative_nativeVersion(
    _env: JNIEnv,
    _this: JObject,
) -> jint {
    tinyasr::version() as jint
}

/// Загружает модель `.tzf` и `silero_vad.onnx` с диска. Возвращает дескриптор или 0 (и бросает IOException).
#[no_mangle]
pub extern "system" fn Java_ru_msklad_scanner_voice_TinyAsrNative_nativeLoad(
    mut env: JNIEnv,
    _this: JObject,
    asr_path: JString,
    vad_path: JString,
    threads: jint,
) -> jlong {
    let asr: String = match env.get_string(&asr_path) {
        Ok(s) => s.into(),
        Err(_) => {
            throw(&mut env, "не прочитан путь к модели");
            return 0;
        }
    };
    let vad: String = match env.get_string(&vad_path) {
        Ok(s) => s.into(),
        Err(_) => {
            throw(&mut env, "не прочитан путь к VAD");
            return 0;
        }
    };
    match tinyasr::Models::load_file(&asr, &vad) {
        Ok(mut models) => {
            models.set_threads(threads.max(1) as usize);
            let engine = Box::new(Engine { models });
            Box::into_raw(engine) as jlong
        }
        Err(reason) => {
            throw(&mut env, reason);
            0
        }
    }
}

/// Распознаёт запись целиком: моно float 16 кГц в [-1, 1]. Возвращает текст (с пунктуацией) или null.
#[no_mangle]
pub extern "system" fn Java_ru_msklad_scanner_voice_TinyAsrNative_nativeTranscribe(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    samples: JFloatArray,
    beam: jint,
) -> jstring {
    if handle == 0 {
        throw(&mut env, "модель не загружена");
        return std::ptr::null_mut();
    }
    // SAFETY: дескриптор выдан nativeLoad и ещё не освобождён nativeFree; вызовы сериализованы в Kotlin.
    let engine = unsafe { &*(handle as *const Engine) };
    let len = match env.get_array_length(&samples) {
        Ok(n) => n.max(0) as usize,
        Err(_) => {
            throw(&mut env, "не прочитан массив аудио");
            return std::ptr::null_mut();
        }
    };
    let mut pcm = vec![0f32; len];
    if len > 0 && env.get_float_array_region(&samples, 0, &mut pcm).is_err() {
        throw(&mut env, "не прочитан массив аудио");
        return std::ptr::null_mut();
    }
    let text = transcribe(engine, &pcm, beam);
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Освобождает модель. Повторный вызов с тем же дескриптором недопустим.
#[no_mangle]
pub extern "system" fn Java_ru_msklad_scanner_voice_TinyAsrNative_nativeFree(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: указатель получен из Box::into_raw в nativeLoad и освобождается один раз.
    unsafe {
        drop(Box::from_raw(handle as *mut Engine));
    }
}

/// Полный проход по готовой записи. Пустой языковой список невозможен: заданы LANGS.
fn transcribe(engine: &Engine, pcm: &[f32], beam: jint) -> String {
    let mut transcription =
        tinyasr::Transcription::new(&engine.models, LANGS, beam.max(1) as usize);
    transcription.push(pcm);
    transcription.finish();
    let mut out = String::new();
    for piece in &mut transcription {
        for word in piece {
            if !out.is_empty() && !word.join {
                out.push(' ');
            }
            out.push_str(&word.text);
        }
    }
    out.trim().to_string()
}

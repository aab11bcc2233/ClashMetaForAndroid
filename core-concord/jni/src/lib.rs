//! The JNI glue between CMFA's `:core-concord` module and Concord's C ABI.
//! Modelled on FlClash's android/core/jni glue (same core, same ABI).

#[cfg(target_os = "android")]
mod concord;
#[cfg(target_os = "android")]
mod diag;
#[cfg(target_os = "android")]
mod glue;
#[cfg(target_os = "android")]
mod logcat;

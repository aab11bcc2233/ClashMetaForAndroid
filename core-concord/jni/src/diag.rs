//! Native crash breadcrumbs for the diag log: on SIGSEGV/SIGABRT/
//! SIGBUS/SIGILL append one line (signal, pid, unix time) to the diag
//! file, then restore the default handler and re-raise so the crash
//! itself is unchanged. Everything in the handler is async-signal-safe
//! (open/write/close on a preformatted stack buffer; no allocation, no
//! locks, no JNI). This only proves "native died of signal N at T" —
//! the full tombstone stays with the system.

use std::ffi::{c_char, c_void};
use std::sync::atomic::{AtomicPtr, Ordering};

type SigHandler = Option<extern "C" fn(i32)>;

unsafe extern "C" {
    fn signal(signum: i32, handler: SigHandler) -> SigHandler;
    fn raise(signum: i32) -> i32;
    fn open(path: *const c_char, flags: i32, ...) -> i32;
    fn write(fd: i32, buf: *const c_void, count: usize) -> isize;
    fn close(fd: i32) -> i32;
    fn getpid() -> i32;
    fn time(t: *mut i64) -> i64;
}

const SIGILL: i32 = 4;
const SIGABRT: i32 = 6;
const SIGBUS: i32 = 7;
const SIGSEGV: i32 = 11;
const O_WRONLY: i32 = 0o1;
const O_CREAT: i32 = 0o100;
const O_APPEND: i32 = 0o2000;

/// NUL-terminated diag file path, leaked on install (replaced on
/// re-install; the old buffer leaks too, a few dozen bytes per day).
static PATH: AtomicPtr<u8> = AtomicPtr::new(std::ptr::null_mut());

extern "C" fn on_signal(signum: i32) {
    let path = PATH.load(Ordering::SeqCst);
    if !path.is_null() {
        // Format by hand into a stack buffer: no allocation allowed.
        // Plain fns, not closures: two closures capturing each other
        // (num calling push) do not pass the borrow checker.
        fn push(buf: &mut [u8; 160], len: &mut usize, bytes: &[u8]) {
            for &b in bytes {
                if *len < buf.len() {
                    buf[*len] = b;
                    *len += 1;
                }
            }
        }
        fn num(buf: &mut [u8; 160], len: &mut usize, mut value: i64) {
            let mut digits = [0u8; 20];
            let mut n = 0usize;
            if value < 0 {
                push(buf, len, b"-");
                value = -value;
            }
            if value == 0 {
                push(buf, len, b"0");
                return;
            }
            while value > 0 {
                digits[n] = b'0' + (value % 10) as u8;
                value /= 10;
                n += 1;
            }
            while n > 0 {
                n -= 1;
                push(buf, len, &digits[n..n + 1]);
            }
        }
        let mut buf = [0u8; 160];
        let mut len = 0usize;
        push(&mut buf, &mut len, b"native-signal sig=");
        num(&mut buf, &mut len, signum as i64);
        push(&mut buf, &mut len, b" pid=");
        num(&mut buf, &mut len, unsafe { getpid() } as i64);
        push(&mut buf, &mut len, b" unix=");
        num(&mut buf, &mut len, unsafe { time(std::ptr::null_mut()) });
        push(&mut buf, &mut len, b"\n");
        unsafe {
            let fd = open(path as *const c_char, O_WRONLY | O_CREAT | O_APPEND, 0o644);
            if fd >= 0 {
                let _ = write(fd, buf.as_ptr() as *const c_void, len);
                let _ = close(fd);
            }
            // Restore default and re-raise: do not swallow the crash.
            signal(signum, None);
            raise(signum);
        }
    }
    // No path installed (or raise returned): still die by the signal.
    unsafe {
        signal(signum, None);
        raise(signum);
    }
    let _ = std::hint::black_box(0 as *mut c_void);
}

pub fn install(path: &str) {
    let mut bytes = path.as_bytes().to_vec();
    bytes.push(0);
    let leaked = Box::leak(bytes.into_boxed_slice());
    PATH.store(leaked.as_mut_ptr(), Ordering::SeqCst);
    unsafe {
        for sig in [SIGSEGV, SIGABRT, SIGBUS, SIGILL] {
            signal(sig, Some(on_signal));
        }
    }
}

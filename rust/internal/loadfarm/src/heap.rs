//! What the process's heap holds, counted as it's allocated and freed, since Rust has no runtime to ask, as Go and the
//! JVM do.

use std::{
    alloc::{GlobalAlloc, Layout, System},
    sync::atomic::{AtomicUsize, Ordering::Relaxed},
};

#[global_allocator]
static HEAP: Counted = Counted;
static HELD: AtomicUsize = AtomicUsize::new(0);

/// The bytes allocated and not yet freed.
pub fn held() -> usize {
    HELD.load(Relaxed)
}

/// The system's allocator, with what it gives counted.
struct Counted;

// SAFETY: each call is the system allocator's, with what the caller gave, and its answer is given back as it came.
// Those GlobalAlloc has a default for are here too, since the defaults are slower than the system's
unsafe impl GlobalAlloc for Counted {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        counted(unsafe { System.alloc(layout) }, 0, layout.size())
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        counted(unsafe { System.alloc_zeroed(layout) }, 0, layout.size())
    }

    unsafe fn realloc(&self, block: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        counted(unsafe { System.realloc(block, layout, size) }, layout.size(), size)
    }

    unsafe fn dealloc(&self, block: *mut u8, layout: Layout) {
        unsafe { System.dealloc(block, layout) };
        HELD.fetch_sub(layout.size(), Relaxed);
    }
}

/// Counts a block of `now` bytes in place of one of `before`, unless there was no memory for it, which leaves that one.
fn counted(block: *mut u8, before: usize, now: usize) -> *mut u8 {
    if !block.is_null() {
        // It wraps, so a block that shrank takes away what it gave up
        HELD.fetch_add(now.wrapping_sub(before), Relaxed);
    }
    block
}

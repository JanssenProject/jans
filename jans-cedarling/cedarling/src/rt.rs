// This software is available under the Apache-2.0 license.
//
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! Runtime services that differ between native and WASM: timers and task spawning.
//! `clippy.toml` bans raw Tokio timers, spawns and `spawn_local` elsewhere, so use these.

use std::future::Future;
use std::pin::Pin;
use std::time::Duration;

/// Future returned by [`sleep`].
#[cfg(not(target_family = "wasm"))]
pub(crate) type Sleep = tokio::time::Sleep;

/// Future returned by [`sleep`].
#[cfg(target_family = "wasm")]
pub(crate) type Sleep = gloo_timers::future::TimeoutFuture;

/// Completes after approximately `duration`.
///
/// On native targets this uses [`tokio::time::sleep`]. On WebAssembly it uses a browser
/// timer so background work (for example status list refresh) does not require a Tokio
/// reactor; there a wait is capped at about 24.8 days, see [`browser_timeout_millis`].
pub(crate) fn sleep(duration: Duration) -> Sleep {
    #[cfg(not(target_family = "wasm"))]
    {
        #[expect(
            clippy::disallowed_methods,
            reason = "native branch of the cross-platform wrapper"
        )]
        tokio::time::sleep(duration)
    }

    #[cfg(target_family = "wasm")]
    {
        gloo_timers::future::TimeoutFuture::new(browser_timeout_millis(duration))
    }
}

/// The delay of a browser timer for `duration`. `setTimeout` takes an `i32`, so a
/// longer delay would turn negative and fire at once; it is capped instead, and a
/// caller that needs a longer wait checks the time again when it fires.
#[cfg(any(target_family = "wasm", test))]
fn browser_timeout_millis(duration: Duration) -> u32 {
    const MAX_MILLIS: u32 = i32::MAX.unsigned_abs();
    u32::try_from(duration.as_millis()).map_or(MAX_MILLIS, |millis| millis.min(MAX_MILLIS))
}

/// What [`run_steps`] hands back: the state after the last step, and one output
/// per item, in item order.
#[derive(Debug)]
pub(crate) struct Steps<S, O> {
    pub(crate) state: S,
    pub(crate) outputs: Vec<O>,
}

/// Runs `step` on each of `items` in order, threading `state` through, without
/// holding up other tasks: for CPU-heavy work such as signing or hashing.
///
/// On native targets the whole run goes to the blocking pool, and a panicking
/// step comes back as [`TaskEnded`]. WebAssembly has one thread, so the run stays
/// on it and hands the thread back to the browser event loop ([`Yielder`])
/// whenever a slice of [`STEP_SLICE_MILLIS`] has passed; a panic there aborts the module, so the
/// result is always `Ok`.
pub(crate) async fn run_steps<S, I, O, F>(
    state: S,
    items: Vec<I>,
    step: F,
) -> Result<Steps<S, O>, TaskEnded>
where
    S: Send + 'static,
    I: Send + 'static,
    O: Send + 'static,
    F: FnMut(&mut S, I) -> O + Send + 'static,
{
    #[cfg(not(target_family = "wasm"))]
    {
        #[expect(
            clippy::disallowed_methods,
            reason = "native branch of the cross-platform wrapper"
        )]
        tokio::task::spawn_blocking(move || run_all(state, items, step))
            .await
            .map_err(|err| TaskEnded(err.to_string()))
    }

    #[cfg(target_family = "wasm")]
    {
        let mut state = state;
        let mut step = step;
        let mut outputs = Vec::with_capacity(items.len());
        let yielder = Yielder::new();
        let mut slice_start = js_sys::Date::now();
        for item in items {
            // Read on every step: `std::time::Instant` is not available on
            // `wasm32-unknown-unknown`, and `Date.now()` is one call returning a
            // number, where `chrono::Utc::now()` builds a JS `Date` object each
            // time. Measured in headless Chrome 157 (release build): 0.035-0.05 us
            // per call against 0.10-0.16 us for `chrono::Utc::now()`, while an
            // Ed25519 signature of 1 KiB takes 23-28 us, so a TRACE signing step
            // pays about 0.2% for it, not worth reading only every few steps.
            let now = js_sys::Date::now();
            if now - slice_start >= STEP_SLICE_MILLIS {
                yielder.yield_now().await;
                slice_start = js_sys::Date::now();
            } else if now < slice_start {
                // The wall clock went back: the slice counts from now.
                slice_start = now;
            }
            outputs.push(step(&mut state, item));
        }
        Ok(Steps { state, outputs })
    }
}

/// The steps of a native [`run_steps`], on a blocking pool thread.
#[cfg(not(target_family = "wasm"))]
fn run_all<S, I, O>(
    mut state: S,
    items: Vec<I>,
    mut step: impl FnMut(&mut S, I) -> O,
) -> Steps<S, O> {
    let outputs = items
        .into_iter()
        .map(|item| step(&mut state, item))
        .collect();
    Steps { state, outputs }
}

/// How long [`run_steps`] runs on WebAssembly before it hands the thread back.
/// Timed rather than counted, so a caller need not know what one step costs.
/// [`Yielder`] resumes at once, so the slice is set for the page, not for a timer:
/// about one 60 Hz frame, far below the 50 ms after which the browser reports a
/// long task.
#[cfg(target_family = "wasm")]
const STEP_SLICE_MILLIS: f64 = 16.0;

/// Hands the thread back to the browser event loop, so it runs authorization
/// calls and UI events, and resumes right after them. A re-woken future would
/// only reorder the microtask queue and never reach the event loop.
///
/// A message to self, not a zero timer: from the sixth nested `setTimeout(0)`
/// the browser waits at least 4 ms. Measured in headless Chrome 157 (release
/// build), 12 yields in a row: zero timers resumed after 0.01-0.7 ms for the
/// first six, then after 4.2 ms each; messages through one channel after
/// 0.02-1.1 ms each, mostly under 0.1 ms. One channel serves a whole run.
#[cfg(target_family = "wasm")]
struct Yielder {
    /// `None` where the runtime has no `MessageChannel`; a zero timer then.
    channel: Option<web_sys::MessageChannel>,
}

#[cfg(target_family = "wasm")]
impl Yielder {
    fn new() -> Self {
        Self {
            channel: web_sys::MessageChannel::new().ok(),
        }
    }

    async fn yield_now(&self) {
        // Send a message to ourselves: it resumes the task as the next event loop
        // task, sooner than a timer, which waits at least 4 ms once nested.
        let Some(channel) = &self.channel else {
            sleep(Duration::ZERO).await;
            return;
        };
        let port = channel.port1();
        // `arrived` resolves when the message is delivered to `port1`; setting
        // `onmessage` also starts the port.
        let arrived = js_sys::Promise::new(&mut |resolve, _reject| {
            port.set_onmessage(Some(&resolve));
        });
        if channel
            .port2()
            .post_message(&js_sys::wasm_bindgen::JsValue::UNDEFINED)
            .is_err()
        {
            sleep(Duration::ZERO).await;
            return;
        }
        // The yield itself: the task suspends here, as `JsFuture` stays pending
        // until `arrived` resolves. Meanwhile the event loop runs what is queued
        // before the message (input, rendering, other promises such as
        // authorization calls); delivering the message wakes the task, and
        // `wasm-bindgen-futures` polls it again. The promise is never rejected.
        let _message = wasm_bindgen_futures::JsFuture::from(arrived).await;
    }
}

/// Node.js keeps the process alive while a port has a message handler, so the
/// ports close with the run, also when its future is dropped mid-run.
#[cfg(target_family = "wasm")]
impl Drop for Yielder {
    fn drop(&mut self) {
        if let Some(channel) = &self.channel {
            let port = channel.port1();
            port.set_onmessage(None);
            port.close();
            channel.port2().close();
        }
    }
}

/// Fires every `period`, starting one `period` after creation.
///
/// Replaces `tokio::time::interval` with `MissedTickBehavior::Delay`, which needs a Tokio
/// timer. The deadline lives in the ticker, not in the [`Ticker::tick`] future, so a
/// `tokio::select!` that drops an unfinished tick for another branch does not push the
/// next tick back.
pub(crate) struct Ticker {
    period: Duration,
    next: Pin<Box<Sleep>>,
}

impl Ticker {
    pub(crate) fn new(period: Duration) -> Self {
        Self {
            period,
            next: Box::pin(sleep(period)),
        }
    }

    /// Waits for the next deadline. A tick that comes late starts the next period from
    /// when it fired, so ticks never burst to catch up.
    pub(crate) async fn tick(&mut self) {
        self.next.as_mut().await;
        // No await between the deadline passing and the reset: a cancelled tick keeps
        // the old deadline, a finished one always has a new one.
        self.next.set(sleep(self.period));
    }
}

/// `Send` on native targets, where a task may move between threads; no bound on
/// WASM, where tasks stay on the one thread. Lets code spawn on both targets.
#[cfg(not(target_family = "wasm"))]
pub(crate) trait MaybeSend: Send {}
#[cfg(not(target_family = "wasm"))]
impl<T: Send> MaybeSend for T {}

/// `Send` on native targets, where a task may move between threads; no bound on
/// WASM, where tasks stay on the one thread. Lets code spawn on both targets.
#[cfg(target_family = "wasm")]
pub(crate) trait MaybeSend {}
#[cfg(target_family = "wasm")]
impl<T> MaybeSend for T {}

/// Helper function for spawning async tasks
///
/// Use this instead of the following:
/// - [`tokio::spawn`]
/// - `wasm_bindgen_futures::spawn_local`
#[cfg(not(target_family = "wasm"))]
pub fn spawn_task<F>(future: F) -> JoinHandle<F::Output>
where
    F: Future + Send + 'static,
    F::Output: Send + 'static,
{
    #[expect(
        clippy::disallowed_methods,
        reason = "native branch of the cross-platform wrapper"
    )]
    let handle = tokio::spawn(future);
    JoinHandle { handle }
}

/// Helper function for spawning async tasks
///
/// Use this instead of the following:
/// - [`tokio::spawn`]
/// - [`wasm_bindgen_futures::spawn_local`]
#[cfg(target_family = "wasm")]
pub fn spawn_task<F>(future: F) -> JoinHandle<F::Output>
where
    F: Future + 'static,
    F::Output: Send + 'static,
{
    let (tx, rx) = futures::channel::oneshot::channel();

    #[expect(
        clippy::disallowed_methods,
        reason = "WASM branch of the cross-platform wrapper"
    )]
    wasm_bindgen_futures::spawn_local({
        async move {
            let result = future.await;
            _ = tx.send(result);
        }
    });

    JoinHandle { receiver: rx }
}

/// A spawned task that did not finish: it panicked or was cancelled.
#[derive(Debug, thiserror::Error)]
#[error("{0}")]
pub struct TaskEnded(String);

/// This is a helper struct for managing the async handles.
///
/// This is needed because the WASM bindings need special treatment.
#[derive(Debug)]
pub struct JoinHandle<T>
where
    T: Send + 'static,
{
    #[cfg(not(target_family = "wasm"))]
    handle: tokio::task::JoinHandle<T>,

    #[cfg(target_family = "wasm")]
    receiver: futures::channel::oneshot::Receiver<T>,
}

impl<T> JoinHandle<T>
where
    T: Send + 'static,
{
    /// Like [`Self::await_result`], for a caller that must not fail with the
    /// task: an error says why it did not finish.
    pub async fn try_await_result(self) -> Result<T, TaskEnded> {
        #[cfg(not(target_family = "wasm"))]
        {
            self.handle.await.map_err(|err| TaskEnded(err.to_string()))
        }

        #[cfg(target_family = "wasm")]
        {
            self.receiver
                .await
                .map_err(|_| TaskEnded("the task was dropped before completing".to_string()))
        }
    }

    pub async fn await_result(self) -> T {
        #[cfg(not(target_family = "wasm"))]
        {
            self.handle.await.expect("Task panicked")
        }

        #[cfg(target_family = "wasm")]
        {
            self.receiver
                .await
                .expect("Task was dropped before completing")
        }
    }
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::task::{Context, Poll, Waker};

    use super::*;

    fn poll_once<F: Future>(fut: Pin<&mut F>) -> Poll<F::Output> {
        fut.poll(&mut Context::from_waker(Waker::noop()))
    }

    #[test]
    fn browser_timeout_is_capped_at_i32_max() {
        assert_eq!(
            browser_timeout_millis(Duration::from_millis(1_500)),
            1_500,
            "a short delay is kept"
        );
        for long in [
            Duration::from_millis(u64::from(i32::MAX.unsigned_abs()) + 1),
            Duration::from_secs(30 * 24 * 3600),
            Duration::MAX,
        ] {
            assert_eq!(
                browser_timeout_millis(long),
                i32::MAX.unsigned_abs(),
                "a delay beyond `i32::MAX` ms would make `setTimeout` fire at once: {long:?}"
            );
        }
    }

    #[tokio::test(start_paused = true)]
    async fn ticker_fires_one_period_apart() {
        let period = Duration::from_secs(10);
        let start = tokio::time::Instant::now();
        let mut ticker = Ticker::new(period);

        ticker.tick().await;
        assert_eq!(
            start.elapsed(),
            period,
            "first tick should come one period after creation"
        );

        ticker.tick().await;
        assert_eq!(
            start.elapsed(),
            period * 2,
            "second tick should come one period later"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn cancelled_tick_keeps_its_deadline() {
        let period = Duration::from_secs(10);
        let start = tokio::time::Instant::now();
        let mut ticker = Ticker::new(period);

        tokio::time::advance(Duration::from_secs(6)).await;
        {
            let tick = std::pin::pin!(ticker.tick());
            assert!(
                poll_once(tick).is_pending(),
                "tick should not fire before the deadline"
            );
        }

        ticker.tick().await;
        assert_eq!(
            start.elapsed(),
            period,
            "a dropped tick future must not restart the period"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn late_tick_delays_the_next_one() {
        let period = Duration::from_secs(10);
        let start = tokio::time::Instant::now();
        let mut ticker = Ticker::new(period);

        tokio::time::advance(Duration::from_secs(25)).await;
        ticker.tick().await;
        assert_eq!(
            start.elapsed(),
            Duration::from_secs(25),
            "late tick fires at once"
        );

        ticker.tick().await;
        assert_eq!(
            start.elapsed(),
            Duration::from_secs(35),
            "next tick should come one period after the late one, not burst"
        );
    }

    #[cfg(not(target_family = "wasm"))]
    #[tokio::test]
    async fn cancelled_task_is_an_error_not_a_panic() {
        let join = spawn_task(std::future::pending::<()>());
        join.handle.abort();
        let err = join
            .try_await_result()
            .await
            .expect_err("a cancelled task did not finish");
        assert!(
            err.to_string().contains("cancelled"),
            "the error says the task was cancelled: {err}"
        );
    }

    #[tokio::test]
    async fn run_steps_threads_state_and_keeps_item_order() {
        let Steps { state, outputs } = run_steps(0_u32, vec![1_u32, 2, 3], |sum, item| {
            *sum += item;
            *sum
        })
        .await
        .expect("steps that do not panic should finish");

        assert_eq!(
            state, 6,
            "each step should see the state the previous one left"
        );
        assert_eq!(outputs, vec![1, 3, 6], "outputs should follow item order");
    }

    #[tokio::test]
    async fn run_steps_runs_off_the_runtime_thread() {
        let runtime_thread = std::thread::current().id();
        let Steps { outputs, .. } =
            run_steps((), vec![(); 3], |(), ()| std::thread::current().id())
                .await
                .expect("steps that do not panic should finish");

        assert!(
            outputs.iter().all(|thread| *thread != runtime_thread),
            "steps should run on the blocking pool, not on the runtime thread"
        );
    }

    #[tokio::test]
    async fn run_steps_returns_a_panicking_step_as_task_ended() {
        let err = run_steps((), vec![1, 2], |(), item: u32| {
            assert!(item < 2, "test step panics");
        })
        .await
        .expect_err("a panicking step should end the run");

        assert!(
            err.to_string().contains("panicked"),
            "the error should say the task panicked: {err}"
        );
    }
}

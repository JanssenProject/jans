// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

//! A background ticker together with the token that stops it, so a caller
//! cannot stop one ticker and wait for another.

use std::future::Future;

use tokio_util::sync::CancellationToken;

use crate::rt::{JoinHandle, MaybeSend, spawn_task};

#[derive(Debug)]
pub(super) struct TickerTask {
    cancel_tkn: CancellationToken,
    handle: JoinHandle<()>,
}

impl TickerTask {
    /// Spawns `run`, which returns once the token it gets is cancelled.
    pub(super) fn spawn<F>(run: impl FnOnce(CancellationToken) -> F) -> Self
    where
        F: Future<Output = ()> + MaybeSend + 'static,
    {
        let cancel_tkn = CancellationToken::new();
        let handle = spawn_task(run(cancel_tkn.clone()));
        Self { cancel_tkn, handle }
    }

    /// Stops the ticker without waiting, for [`Drop`].
    pub(super) fn cancel(&self) {
        self.cancel_tkn.cancel();
    }

    /// Stops the ticker and waits until its current tick ends.
    pub(super) async fn shut_down(self) {
        self.cancel_tkn.cancel();
        () = self.handle.await_result().await;
    }
}

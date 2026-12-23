
# SparKV

SparKV is an expirable in-memory key-value store for Rust.

It is a fork of [sparkv](https://github.com/uzyn/sparkv)

## Features

1. Expiry per entry instead of a store-wide TTL; the caller builds it with `ExpiresAt::after`.
2. Automatically clears expired entries by default.
3. String keys, generic values, and index keys to find or remove a group of entries.
4. Limits on the number of entries and the longest TTL, and an optional item-size limit for value
   types that implement `ItemSize`.
5. SparKV is intentionally not an LRU cache; when full it can evict the entry that expires first.

## Usage

SparKV is internal to Cedarling; the memory logger, the token cache and the context data store use it.

```rust,ignore
use crate::sparkv::{Config, ExpiresAt, HashMapSparKV};

let mut store = HashMapSparKV::<String>::new(Config::default());
let expires_at = ExpiresAt::after(Utc::now(), Duration::seconds(60))?;
store.set("key", "value".to_string(), expires_at, vec!["tag".to_string()])?;
let value = store.get("key");
let removed = store.remove_by_index("tag");
```

See `config.rs` for the configuration options.

## License

MIT License<br>
Copyright © 2024 U-Zyn Chua

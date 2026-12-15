// This software is available under the Apache-2.0 license.
// See https://www.apache.org/licenses/LICENSE-2.0.txt for full text.
//
// Copyright (c) 2024, Gluu, Inc.

/// The size a stored value counts against an item-size limit, as the value's type
/// defines it. Only a type that implements it can have a limit.
pub(crate) trait ItemSize {
    fn item_size(&self) -> usize;
}

---
when: BoundedArray|has no member named 'BoundedArray'|std\.fifo|LinearFifo
---
std.BoundedArray is gone. A list with fixed storage is an ArrayList over a buffer:
  var storage: [4]u8 = undefined;
  var list: std.ArrayList(u8) = .initBuffer(&storage);
  list.appendAssumeCapacity(x);   // or: try list.appendBounded(x); fails with error.OutOfMemory when full
The items are list.items (BoundedArray's .slice()), the count list.items.len.

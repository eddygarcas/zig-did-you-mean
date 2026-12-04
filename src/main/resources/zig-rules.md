- `**` array repetition was REMOVED. Fill an array with one value: `const a: [10]u8 = @splat(0);` (needs a result type).
  Repeating a one-character string, `"x" ** n`, meant filling with that byte: `@splat('x')`.
- A variable cannot be used in its own initializer.
- "x" is a string, 'x' is a single byte (u8).
- Strings are compared with std.mem.eql(u8, a, b), joined at comptime with ++.
- No ++/-- statements: use += 1. No && or ||: use and / or. No ?: : use if (c) a else b.
- Casts take one argument and use the result type: const b: u8 = @intCast(a);
- Loops: for (items) |item| { }  and for (0..n) |i| { }
- Optionals: orelse, .?, if (opt) |v|. Errors: try, catch.

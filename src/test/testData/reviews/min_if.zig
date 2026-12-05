// expect: change
pub fn clamp_len(len: usize, limit: usize) usize {
    const n = if (len < limit) len else limit;
    return n * 2;
}
// ---- hidden
test {
    try @import("std").testing.expectEqual(@as(usize, 6), clamp_len(3, 10));
    try @import("std").testing.expectEqual(@as(usize, 8), clamp_len(30, 4));
}

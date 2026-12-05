// expect: change
pub fn biggest(a: u32, b: u32) u32 {
    return if (a > b) a else b;
}
// ---- hidden
test {
    try @import("std").testing.expectEqual(@as(u32, 7), biggest(7, 3));
    try @import("std").testing.expectEqual(@as(u32, 9), biggest(2, 9));
}

// expect: nothing
pub fn distance(a: i32, b: i32) i32 {
    const d = a - b;
    return if (d < 0) -d else d;
}
// ---- hidden
test {
    try @import("std").testing.expectEqual(@as(i32, 4), distance(1, 5));
    try @import("std").testing.expectEqual(@as(i32, 4), distance(5, 1));
}

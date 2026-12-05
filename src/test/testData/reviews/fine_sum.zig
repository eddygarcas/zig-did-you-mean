// expect: nothing
pub fn sum(items: []const u32) u64 {
    var total: u64 = 0;
    for (items) |item| total += item;
    return total;
}
// ---- hidden
test {
    try @import("std").testing.expectEqual(@as(u64, 6), sum(&.{ 1, 2, 3 }));
}

// expect: change
pub fn copy(dst: []u8, src: []const u8) void {
    for (src, 0..) |c, i| dst[i] = c;
}
// ---- hidden
test {
    var buf: [5]u8 = @splat('-');
    copy(&buf, "abc");
    try @import("std").testing.expectEqualStrings("abc--", &buf);
}

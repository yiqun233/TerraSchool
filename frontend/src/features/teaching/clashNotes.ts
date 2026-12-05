/** 保存时留痕的通勤冲突码（DEC-030）：与旧系统一致，冲突课次照存、教师被剥离。 */
export const CLASH_NOTE: Record<string, string> = {
  TEACHER_DISTANCE_CLASH: "教师与上一节课之间通勤时间不足，教师未绑定",
  STUDENT_DISTANCE_CLASH: "学员与上一节课之间通勤时间不足",
};

/** 把 clash_flags（分号分隔的冲突码）翻成可读文案；未知码原样保留，便于发现新码。 */
export function storedClashNotes(flags?: string): string[] {
  return (flags ?? "")
    .split(";")
    .filter(Boolean)
    .map((code) => CLASH_NOTE[code] ?? code);
}

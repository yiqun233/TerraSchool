package org.teraschool.archive.api;

import java.util.UUID;

/**
 * 学员档案审核命令。
 *
 * <p>{@code decision} 只接受 APPROVE、REJECT、RESET：REJECT 必须给出无效原因；RESET 把已通过档案退回待审，
 * 只有在该学员没有任何报名事实时才允许。{@code expectedVersion} 对应档案独立的审核版本，不复用资料版本。
 */
public record StudentReview(UUID requestId, String decision, String reason, Long expectedVersion) {}

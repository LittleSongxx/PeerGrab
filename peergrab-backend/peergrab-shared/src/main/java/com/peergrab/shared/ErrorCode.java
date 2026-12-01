package com.peergrab.shared;

/**
 * 业务错误码。抢单是高失败率场景（N 抢 1 时绝大多数请求都会失败），
 * 所以"抢不到"不是异常而是正常返回码，只有真正的异常状况才抛异常。
 */
public enum ErrorCode {

    OK("成功"),

    // 抢单结果码
    SLOT_FULL("名额已满"),
    ALREADY_GRABBED("你已抢过该任务"),
    ERRAND_NOT_GRABBABLE("任务当前不可抢"),
    DUPLICATE_REQUEST("重复请求"),
    GRAB_CONFLICT("并发冲突，抢单失败"),
    GRAB_RATE_LIMITED("当前任务过热，请稍后再试"),
    SELF_GRAB_FORBIDDEN("不能抢自己发布的任务"),

    // 持久请求幂等（抢单请求 v2）
    REQUEST_PROCESSING("抢单请求处理中"),
    REQUEST_CONFLICT("请求键与已有请求内容不匹配"),
    REQUEST_EXPIRED("抢单请求已过期，请重新发起"),
    REQUEST_NOT_FOUND("抢单请求不存在"),
    DEPENDENCY_UNAVAILABLE("依赖服务暂不可用，请稍后重试"),

    // 资格
    CREDIT_TOO_LOW("信用分不足"),
    TOO_MANY_ONGOING("在途任务数已达上限"),

    // 资金
    INSUFFICIENT_BALANCE("余额不足"),
    ESCROW_ALREADY_EXISTS("该任务已托管"),
    ESCROW_NOT_FOUND("托管单不存在"),
    ESCROW_NOT_HELD("托管单已结算或已退款"),
    ALREADY_SETTLED("任务已结算"),
    ALREADY_REFUNDED("任务已退款"),
    SETTLE_CONFLICT("并发冲突，结算失败"),
    REFUND_CONFLICT("并发冲突，退款失败"),

    // 确认与流转
    NOT_CURRENT_GRABBER("你不是当前抢中者"),
    ALREADY_CONFIRMED("任务已确认"),
    CONFIRM_DEADLINE_EXPIRED("确认时限已过，任务将自动流转"),
    TRANSFER_SKIPPED("流转已失效（状态或轮次不匹配）"),
    NO_CANDIDATE("候选队列为空"),

    // 状态与权限
    NOT_PUBLISHER("你不是该任务的发单人"),
    NOT_ARBITRABLE("任务当前不可仲裁"),
    ROLE_NOT_ALLOWED("当前身份不能参与交易"),
    TOO_MANY_ATTEMPTS("尝试次数过多，请稍后再试"),
    ADMIN_ONLY("需要管理员权限"),
    USER_NOT_FOUND("用户不存在"),
    USER_DISABLED("账号已被禁用"),
    USERNAME_TAKEN("用户名已被占用"),
    INVALID_CREDENTIALS("用户名或密码错误"),

    // 学生认证/文件
    STUDENT_NOT_VERIFIED("请先完成学生认证"),
    VERIFICATION_NOT_FOUND("学生认证记录不存在"),
    VERIFICATION_ALREADY_PENDING("已有待审核的学生认证"),
    FILE_NOT_FOUND("文件不存在"),
    FILE_TOO_LARGE("文件超过大小限制"),
    FILE_STORAGE_FULL("上传存储空间不足，请稍后再试"),
    FILE_TYPE_NOT_ALLOWED("文件类型不允许"),

    // 争议/仲裁
    DISPUTE_NOT_FOUND("争议不存在"),
    DISPUTE_NOT_OPEN("争议当前不可处理"),
    EVIDENCE_NOT_ALLOWED("无权提交该争议证据"),
    ARBITRATION_SPLIT_INVALID("部分分账金额不合法"),
    ARBITRATION_NOT_FOUND("裁决记录不存在"),

    // 评价
    REVIEW_NOT_ALLOWED("当前状态不允许评价"),
    ALREADY_REVIEWED("该任务你已经评价过"),
    REVIEW_NOT_FOUND("评价不存在"),

    // 支付/提现
    PAYMENT_FAILED("支付失败，请稍后重试"),
    RECHARGE_NOT_FOUND("充值单不存在"),
    WITHDRAW_INSUFFICIENT("可提现余额不足"),
    WITHDRAW_NOT_PENDING("提现申请不在待审核状态"),
    WITHDRAW_NOT_FOUND("提现申请不存在"),
    HOLD_NOT_FOUND("冻结记录不存在"),

    // 定价
    INVALID_BUILDING("楼栋不存在或不属于该校区"),
    PRICING_RULE_NOT_FOUND("该校区/任务类型没有可用计价规则"),
    QUOTE_REQUIRED("缺少服务端报价"),

    // 候选队列
    CANDIDATE_CLAIM_CONFLICT("候选租约已被其他请求领取"),

    // 通用
    UNAUTHORIZED("未登录或会话已过期"),
    ERRAND_NOT_FOUND("任务不存在"),
    ACCOUNT_NOT_FOUND("账户不存在"),
    ILLEGAL_STATE_TRANSITION("非法状态流转"),
    STALE_VERSION("数据已被并发修改"),
    INVALID_ARGUMENT("请求参数无效"),
    INTERNAL_ERROR("系统内部错误");

    private final String message;

    ErrorCode(String message) {
        this.message = message;
    }

    public String message() {
        return message;
    }
}

package com.psycare.ai.model;

/**
 * 统一返回包装，与原 psycare-server 的 {@code Result<T>} 同形：
 * {@code {"code":200,"msg":"ok","data":...}}。
 *
 * <p>前端 {@code get()} 会检查 {@code body.code !== 200} 并抛错，
 * {@code postRaw()} 再经 {@code unwrapResult()} 取 {@code data} —— 三个字段缺一不可。
 *
 * <p>业务失败一律走 <b>HTTP 200 + body.code</b>（本项目硬约定）：
 * 只有未登录才返回真 401。这里没有登录态，所以全部失败都是 200 + code。
 */
public class Result<T> {

    private int code;
    private String msg;
    private T data;

    public Result() {
    }

    public Result(int code, String msg, T data) {
        this.code = code;
        this.msg = msg;
        this.data = data;
    }

    public static <T> Result<T> ok(T data) {
        return new Result<>(200, "ok", data);
    }

    public static <T> Result<T> fail(int code, String msg) {
        return new Result<>(code, msg, null);
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public String getMsg() {
        return msg;
    }

    public void setMsg(String msg) {
        this.msg = msg;
    }

    public T getData() {
        return data;
    }

    public void setData(T data) {
        this.data = data;
    }
}

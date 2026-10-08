package com.jeequan.jeepay.pay.channel.pppay;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.jeequan.jeepay.core.constants.CS;
import com.jeequan.jeepay.core.entity.RefundOrder;
import com.jeequan.jeepay.core.exception.ResponseException;
import com.jeequan.jeepay.pay.channel.AbstractChannelRefundNoticeService;
import com.jeequan.jeepay.pay.model.MchAppConfigContext;
import com.jeequan.jeepay.core.utils.AmountUtil;
import org.apache.commons.lang3.StringUtils;
import com.jeequan.jeepay.pay.model.PaypalWrapper;

import java.math.BigDecimal;
import com.jeequan.jeepay.pay.rqrs.msg.ChannelRetMsg;
import com.paypal.core.PayPalHttpClient;
import com.paypal.http.HttpResponse;
import com.paypal.http.serializer.Json;
import com.paypal.payments.Refund;
import com.paypal.payments.RefundsGetRequest;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.MutablePair;
import org.springframework.stereotype.Service;

import jakarta.servlet.http.HttpServletRequest;

/**
 * none.
 *
 * @author 陈泉
 * @package com.jeequan.jeepay.pay.channel.pppay
 * @create 2021/11/16 20:39
 */
@Service
@Slf4j
public class PppayChannelRefundNoticeService extends AbstractChannelRefundNoticeService {
    @Override
    public String getIfCode() {
        return CS.IF_CODE.PPPAY;
    }

    @Override
    public MutablePair<String, Object> parseParams(HttpServletRequest request, String urlOrderId,
                                                   NoticeTypeEnum noticeTypeEnum) {
        JSONObject params = JSONUtil.parseObj(getReqParamJSON().toJSONString());
        // 获取退款订单 Paypal ID
        String orderId = params.getByPath("resource.invoice_id", String.class);
        return MutablePair.of(orderId, params);
    }

    @Override
    public ChannelRetMsg doNotice(HttpServletRequest request, Object params, RefundOrder refundOrder,
                                  MchAppConfigContext mchAppConfigContext, NoticeTypeEnum noticeTypeEnum) {
        try {
            JSONObject object = (JSONObject) params;
            // 【安全】退款单号以本地落库的为准。resource.id 来自 webhook 报文，外部可控；
            // 原实现直接拿它去 Paypal 查一笔退款，查到 COMPLETED 就把本地退款单判成功，
            // 既不校验这笔退款是否属于本退款单，也不校验金额。
            // 通过 ConfigContextQueryService 获取 PaypalWrapper，兼容缓存和非缓存模式
            PaypalWrapper wrapper = configContextQueryService.getPaypalWrapper(mchAppConfigContext);
            String localRefundNo = refundOrder.getChannelOrderNo();
            if (StringUtils.isBlank(localRefundNo)) {
                ChannelRetMsg failed = ChannelRetMsg.confirmFail(PaypalWrapper.PPPAY_ORDER_MISMATCH,
                        "本地退款单尚无 Paypal 退款单号，不能通过回调报文补入");
                failed.setResponseEntity(wrapper.textResp("ERROR"));
                return failed;
            }
            // resource.id is caller-controlled.  Never use it as a fallback when the
            // local provider refund id has not been committed yet.
            String orderId = localRefundNo;
            PayPalHttpClient client = wrapper.getClient();

            // 查询退款详情以及状态
            RefundsGetRequest refundRequest = new RefundsGetRequest(orderId);
            HttpResponse<Refund> response = client.execute(refundRequest);

            ChannelRetMsg channelRetMsg = ChannelRetMsg.waiting();
            channelRetMsg.setResponseEntity(wrapper.textResp("ERROR"));

            if (response.statusCode() == 200) {
                // 【安全】校验 Paypal 退款金额与本地退款单金额一致，否则不认
                String mismatch = validateRefundBinding(response.result(), refundOrder);
                if (mismatch != null) {
                    log.error("[pppay] 退款回调与退款单不匹配，refundOrderId={}, ppRefundId={}, 原因={}",
                            refundOrder.getRefundOrderId(), orderId, mismatch);
                    channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.CONFIRM_FAIL);
                    channelRetMsg.setChannelErrCode(PaypalWrapper.PPPAY_ORDER_MISMATCH);
                    channelRetMsg.setChannelErrMsg(mismatch);
                    return channelRetMsg;
                }
                String responseJson = new Json().serialize(response.result());
                channelRetMsg = wrapper.dispatchCode(response.result().status(), channelRetMsg);
                channelRetMsg.setChannelAttach(responseJson);
                channelRetMsg.setChannelOrderId(response.result().id());
                channelRetMsg.setResponseEntity(wrapper.textResp("SUCCESS"));
            } else {
                channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.CONFIRM_FAIL);
                channelRetMsg.setChannelErrCode("201");
                channelRetMsg.setChannelErrMsg("异步退款失败，Paypal 响应非 200");
            }

            return channelRetMsg;
        } catch (Exception e) {
            log.error("error", e);
            throw ResponseException.buildText("ERROR");
        }
    }

    /**
     * 校验 Paypal 退款确实对应这一笔本地退款单。
     *
     * @param refund      Paypal 返回的退款
     * @param refundOrder 本地退款单
     * @return 校验通过返回 null，否则返回不匹配的原因
     */
    public String validateRefundBinding(Refund refund, RefundOrder refundOrder) {
        if (refund == null || refund.amount() == null || refund.amount().value() == null) {
            return "Paypal 退款缺少金额";
        }
        if (StringUtils.isBlank(refundOrder.getRefundOrderId())
                || StringUtils.isBlank(refund.invoiceId())
                || !refundOrder.getRefundOrderId().equals(refund.invoiceId())) {
            return "Paypal 退款归属的本地退款单号与当前退款单不一致";
        }
        String expected = AmountUtil.convertCent2Dollar(refundOrder.getRefundAmount().toString());
        if (new BigDecimal(refund.amount().value()).compareTo(new BigDecimal(expected)) != 0) {
            return "Paypal 退款金额 [" + refund.amount().value() + "] 与本退款单金额 ["
                    + expected + "] 不一致";
        }
        return null;
    }
}

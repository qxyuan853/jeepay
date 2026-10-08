package com.jeequan.jeepay.pay.model;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.jeequan.jeepay.core.entity.PayOrder;
import com.jeequan.jeepay.core.model.params.pppay.PppayNormalMchParams;
import com.jeequan.jeepay.pay.rqrs.msg.ChannelRetMsg;
import com.paypal.core.PayPalEnvironment;
import com.paypal.core.PayPalHttpClient;
import com.paypal.http.HttpResponse;
import com.paypal.http.serializer.Json;
import com.paypal.orders.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import com.jeequan.jeepay.core.utils.AmountUtil;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

/**
 * none.
 *
 * @author 陈泉
 * @package com.jeequan.jeepay.pay.model
 * @create 2021/11/15 19:10
 */
@Slf4j
@Data
@AllArgsConstructor
@NoArgsConstructor
public class PaypalWrapper {

    /** 回调里的 Paypal 订单与本地支付单不匹配（归属或金额对不上） */
    public static final String PPPAY_ORDER_MISMATCH = "PPPAY_ORDER_MISMATCH";

    private PayPalEnvironment environment;
    private PayPalHttpClient client;

    private String notifyWebhook;
    private String refundWebhook;

    public ChannelRetMsg processOrder(String token, PayOrder payOrder) throws IOException {
        return processOrder(token, payOrder, false);
    }

    public List<String> processOrder(String order) {
        return processOrder(order, "null");
    }

    // 解析拼接 ID
    public List<String> processOrder(String order, String afterOrderId) {
        String ppOrderId = "null";
        String ppCatptId = "null";
        if (order != null) {
            if (order.contains(",")) {
                String[] split = order.split(",");
                if (split.length == 2) {
                    ppCatptId = split[1];
                    ppOrderId = split[0];
                }
            }
        }
        if (afterOrderId != null && !"null".equalsIgnoreCase(afterOrderId)) {
            ppOrderId = afterOrderId;
        }

        if ("null".equalsIgnoreCase(ppCatptId)) {
            ppCatptId = null;
        }
        if ("null".equalsIgnoreCase(ppOrderId)) {
            ppOrderId = null;
        }

        return Arrays.asList(ppOrderId, ppCatptId);
    }

    /**
     * 处理并捕获订单
     * 由于 Paypal 创建订单后需要进行一次 Capture(捕获) 才可以正确获取到订单的支付状态
     *
     * @param token
     * @param payOrder
     * @param isCapture
     * @return
     * @throws IOException
     */
    public ChannelRetMsg processOrder(String token, PayOrder payOrder, boolean isCapture) throws IOException {
        // Paypal 创建订单存在一个 Token，当订单捕获之后会有一个 捕获的ID ，退款需要用到
        //
        // 【安全】渠道订单号必须以本地落库的为准。token 来自 webhook 报文，是外部可控的；
        // 原实现用它覆盖 payOrder 上已记录的 Paypal 订单号，等于允许调用方指定“拿哪一笔
        // Paypal 订单来结算这一笔支付单”。只有本地还没有记录渠道单号时，才退回使用 token。
        String ppOrderId = this.processOrder(payOrder.getChannelOrderNo()).get(0);
        if (ppOrderId == null) {
            ppOrderId = this.processOrder(payOrder.getChannelOrderNo(), token).get(0);
        }
        String ppCatptId = this.processOrder(payOrder.getChannelOrderNo()).get(1);

        ChannelRetMsg channelRetMsg = ChannelRetMsg.waiting();
        channelRetMsg.setResponseEntity(textResp("ERROR"));

        // 如果订单 ID 还不存在，等待
        if (ppOrderId == null) {
            channelRetMsg.setChannelErrCode("201");
            channelRetMsg.setChannelErrMsg("捕获订单请求失败");
            return channelRetMsg;
        } else {
            Order order;

            channelRetMsg.setChannelOrderId(ppOrderId + "," + "null");

            // 【安全】先查询订单详情并校验归属与金额，再决定是否捕获。
            // 捕获本身就是一次资金动作，不能在确认这笔 Paypal 订单确实属于本支付单之前执行。
            OrdersGetRequest request = new OrdersGetRequest(ppOrderId);
            HttpResponse<Order> response = this.getClient().execute(request);
            if (response.statusCode() != 200) {
                channelRetMsg.setChannelOrderId(ppOrderId);
                channelRetMsg.setChannelErrCode("200");
                channelRetMsg.setChannelErrMsg("请求订单详情失败");
                return channelRetMsg;
            }
            order = response.result();

            String mismatch = validateOrderBinding(order, payOrder);
            if (mismatch != null) {
                log.error("[pppay] 回调订单与支付单不匹配，payOrderId={}, ppOrderId={}, 原因={}",
                        payOrder.getPayOrderId(), ppOrderId, mismatch);
                channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.CONFIRM_FAIL);
                channelRetMsg.setChannelOrderId(ppOrderId);
                channelRetMsg.setChannelErrCode(PPPAY_ORDER_MISMATCH);
                channelRetMsg.setChannelErrMsg(mismatch);
                return channelRetMsg;
            }

            // 校验通过后，若尚未捕获则执行捕获
            if (ppCatptId == null && isCapture) {
                OrderRequest orderRequest = new OrderRequest();
                OrdersCaptureRequest ordersCaptureRequest = new OrdersCaptureRequest(ppOrderId);
                ordersCaptureRequest.requestBody(orderRequest);

                HttpResponse<Order> captureResponse = this.getClient().execute(ordersCaptureRequest);
                if (captureResponse.statusCode() != 201) {
                    channelRetMsg.setChannelErrCode("201");
                    channelRetMsg.setChannelErrMsg("捕获订单请求失败");
                    return channelRetMsg;
                }
                order = captureResponse.result();
            }

            String status = order.status();
            String orderJsonStr = new Json().serialize(order);
            JSONObject orderJson = JSONUtil.parseObj(orderJsonStr);

            for (PurchaseUnit purchaseUnit : order.purchaseUnits()) {
                if (purchaseUnit.payments() != null) {
                    for (Capture capture : purchaseUnit.payments().captures()) {
                        ppCatptId = capture.id();
                        break;
                    }
                }
            }

            String orderUserId = orderJson.getByPath("payer.payer_id", String.class);

            ChannelRetMsg result = new ChannelRetMsg();
            result.setNeedQuery(true);
            result.setChannelOrderId(ppOrderId + "," + ppCatptId); // 渠道订单号
            result.setChannelUserId(orderUserId);  // 支付用户ID
            result.setChannelAttach(orderJsonStr); // Capture 响应数据
            result.setResponseEntity(textResp("SUCCESS")); // 响应数据
            result.setChannelState(ChannelRetMsg.ChannelState.WAITING); // 默认支付中
            result = dispatchCode(status, result); // 处理状态码
            return result;
        }
    }

    /**
     * 校验 Paypal 订单确实属于这一笔支付单，且金额一致。
     *
     * 回调入口是匿名的，Paypal 订单号又是调用方传进来的，所以在把支付单改成成功之前，
     * 必须用 Paypal 侧返回的数据反查：invoice_id / custom_id 是否就是本支付单号，
     * 金额与币种是否与本支付单一致。任一项不符都不能判成功。
     *
     * @param order    Paypal 返回的订单
     * @param payOrder 本地支付单
     * @return 校验通过返回 null，否则返回不匹配的原因
     */
    public String validateOrderBinding(Order order, PayOrder payOrder) {
        if (order == null || order.purchaseUnits() == null || order.purchaseUnits().isEmpty()) {
            return "Paypal 订单缺少 purchase_units";
        }
        PurchaseUnit unit = order.purchaseUnits().get(0);

        String boundOrderId = unit.invoiceId() != null ? unit.invoiceId() : unit.customId();
        if (boundOrderId == null || !boundOrderId.equals(payOrder.getPayOrderId())) {
            return "Paypal 订单归属的支付单号为 [" + boundOrderId + "]，与本支付单 ["
                    + payOrder.getPayOrderId() + "] 不一致";
        }

        AmountWithBreakdown amount = unit.amountWithBreakdown();
        if (amount == null || amount.value() == null) {
            return "Paypal 订单缺少金额";
        }
        String expected = AmountUtil.convertCent2Dollar(payOrder.getAmount().toString());
        if (new BigDecimal(amount.value()).compareTo(new BigDecimal(expected)) != 0) {
            return "Paypal 订单金额 [" + amount.value() + "] 与本支付单金额 [" + expected + "] 不一致";
        }
        if (payOrder.getCurrency() != null && amount.currencyCode() != null
                && !amount.currencyCode().equalsIgnoreCase(payOrder.getCurrency())) {
            return "Paypal 订单币种 [" + amount.currencyCode() + "] 与本支付单币种 ["
                    + payOrder.getCurrency() + "] 不一致";
        }
        return null;
    }

    /**
     * 处理 Paypal 状态码
     *
     * @param status        状态码
     * @param channelRetMsg 通知信息
     * @return 通知信息
     */
    public ChannelRetMsg dispatchCode(String status, ChannelRetMsg channelRetMsg) {
        if ("SAVED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.WAITING);
        } else if ("APPROVED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.WAITING);
        } else if ("VOIDED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.CONFIRM_FAIL);
        } else if ("COMPLETED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.CONFIRM_SUCCESS);
        } else if ("PAYER_ACTION_REQUIRED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.WAITING);
        } else if ("CREATED".equalsIgnoreCase(status)) {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.WAITING);
        } else {
            channelRetMsg.setChannelState(ChannelRetMsg.ChannelState.UNKNOWN);
        }
        return channelRetMsg;
    }

    public ResponseEntity textResp(String text) {
        HttpHeaders httpHeaders = new HttpHeaders();
        httpHeaders.setContentType(MediaType.TEXT_HTML);
        return new ResponseEntity(text, httpHeaders, HttpStatus.OK);
    }

    public static PaypalWrapper buildPaypalWrapper(PppayNormalMchParams ppPayNormalMchParams){
        PaypalWrapper paypalWrapper = new PaypalWrapper();
        PayPalEnvironment environment = new PayPalEnvironment.Live(ppPayNormalMchParams.getClientId(), ppPayNormalMchParams.getSecret());
        if (ppPayNormalMchParams.getSandbox() == 1) {
            environment = new PayPalEnvironment.Sandbox(ppPayNormalMchParams.getClientId(), ppPayNormalMchParams.getSecret());
        }
        paypalWrapper.setEnvironment(environment);
        paypalWrapper.setClient(new PayPalHttpClient(environment));
        paypalWrapper.setNotifyWebhook(ppPayNormalMchParams.getNotifyWebhook());
        paypalWrapper.setRefundWebhook(ppPayNormalMchParams.getRefundWebhook());
        return paypalWrapper;

    }

}

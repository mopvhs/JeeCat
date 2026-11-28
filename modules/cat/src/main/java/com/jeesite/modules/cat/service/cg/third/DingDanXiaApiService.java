package com.jeesite.modules.cat.service.cg.third;

import cn.hutool.core.map.MapUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.utils.UrlUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.cache.CacheService;
import com.jeesite.modules.cat.service.CsOpLogService;
import com.jeesite.modules.cat.service.FlameHttpService;
import com.jeesite.modules.cat.service.cg.third.dto.JdUnionIdPromotion;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

@Slf4j
@Component
public class DingDanXiaApiService {

    private static List<String> specialSceneIdUrls = new ArrayList<>();
    private static Map<Integer, Integer> failRetrySceneIdMap = new HashMap<>();

    static {
        specialSceneIdUrls.add("https://3.cn/");
        specialSceneIdUrls.add("https://item.jd.com/");

        failRetrySceneIdMap.put(1, 2);
        failRetrySceneIdMap.put(2, 1);
    }

    @Resource
    private CsOpLogService csOpLogService;

    /**
     * 通过unionId获取京东商品链接/活动链接/店铺链接【转链】【升级版】
     * https://www.dingdanxia.com/doc/97/94
     * @return
     */
    public Result<JdUnionIdPromotion> jdByUnionidPromotionWithCoupon(String apiKey, String materialId, long unionId, long positionId) {

        materialId = urlProcessing(materialId);

        String couponUlr = null;
        Result<String> bestCouponUrl = getBestCouponUrl(apiKey, materialId, positionId);
        // HTTP/网络失败或错误页面必须立即终止；普通业务失败、无券仍允许无券推广转链。
        if (bestCouponUrl.getCode() == FlameHttpService.UPSTREAM_FAILURE_CODE) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, bestCouponUrl.getMessage());
        }
        if (Result.isOK(bestCouponUrl)) {
            couponUlr = bestCouponUrl.getResult();
        }

        Result<JdUnionIdPromotion> jdUnionIdPromotionResult = doGetJdByUnionidPromotion(apiKey, materialId, unionId, positionId, couponUlr, null, true);
        try {
            // 接口日志
            csOpLogService.addLog("jd", "dingdanxia", "api_search", "api_search", "通过unionId获取京东商品链接/活动链接/店铺链接【转链】【升级版】", materialId, JsonUtils.toJSONString(jdUnionIdPromotionResult));
        } catch (Exception e) {
            log.error("jdByUnionidPromotionWithCoupon exception {}", unionId, e);
        }

        return jdUnionIdPromotionResult;
    }

    /**
     * 通过unionId获取京东商品链接/活动链接/店铺链接【转链】【升级版】
     * https://www.dingdanxia.com/doc/97/94
     * @return
     */
    public Result<JdUnionIdPromotion> jdByUnionidPromotion(String apiKey, String materialId, long unionId, long positionId) {

        return doGetJdByUnionidPromotion(apiKey, materialId, unionId, positionId, null, null, true);
    }

    /**
     * 通过unionId获取京东商品链接/活动链接/店铺链接【转链】【升级版】
     * https://www.dingdanxia.com/doc/97/94
     * @return
     */
    public Result<JdUnionIdPromotion> doGetJdByUnionidPromotion(String apiKey, String materialId, long unionId, long positionId, String couponUrl, Integer sceneId, boolean failRetry) {

        // 即使调用方遗漏校验，也不把错误页面当推广物料发送；合法 URL、商品 ID 的业务规则不变。
        if (isMarkupContent(materialId)) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "推广物料为 HTML 等无效页面");
        }
        if (sceneId == null) {
            sceneId = getSceneId(materialId);
        }
        String url = "http://api.tbk.dingdanxia.com/jd/by_unionid_promotion?apikey=%s&materialId=%s&unionId=%d&positionId=%d&autoSearch=true&sceneId=%d";
        try {
            String encode = URLEncoder.encode(materialId);
            url = String.format(url, apiKey, encode, unionId, positionId, sceneId);
            if (StringUtils.isNotBlank(couponUrl)) {
                // 优惠券领取链接，在使用优惠券、商品二合一功能时入参，且materialId须为商品详情页链接 需要Urlencode
                String cl = URLEncoder.encode(couponUrl);
                url = url + "&couponUrl=" + cl;
            }

            Result<String> httpResult = FlameHttpService.doGetChecked(url);
            if (!Result.isOK(httpResult)) {
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, httpResult.getMessage());
            }
            String s = httpResult.getResult();
            // 部分网关返回 HTTP 200 错误页，必须在 JSON 解析和 sceneId 业务重试之前拦截。
            if (isMarkupContent(s)) {
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "推广接口返回 HTML 等无效页面");
            }
            try {
                JSONObject jsonObject = JSONObject.parseObject(s);
                if (jsonObject == null) {
                    return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "推广接口未返回有效的 JSON 对象");
                }

                int code = Optional.ofNullable(jsonObject.getInteger("code")).orElse(-1);
                String msg = jsonObject.getString("msg");
                // {"code":200,"msg":"请求成功【success】","data":{"shortURL":"https://u.jd.com/0Q1Qhqo","note":"","is_coupon":0,"couponInfo":[],"commissionInfo":{"commission":42.54,"commissionShare":11.5,"couponCommission":42.54,"endTime":1699027199000,"isLock":1,"plusCommissionShare":11.5,"startTime":1697731200000},"priceInfo":{"lowestCouponPrice":369.9,"lowestPrice":369.9,"lowestPriceType":4,"price":399.9},"pinGouInfo":[],"shopInfo":{"afsFactorScoreRankGrade":"低","afterServiceScore":"3.90","commentFactorScoreRankGrade":"高","logisticsFactorScoreRankGrade":"高","logisticsLvyueScore":"4.30","scoreRankRate":"84.02","shopId":10542949,"shopLabel":"1","shopLevel":5,"shopName":"阿飞和巴弟旗舰店","userEvaluateScore":"4.70"},"skuName":"阿飞和巴弟【11.11预售狂欢】E76kids幼猫粮套餐 E76kids猫粮  4袋","skuId":10088555250634,"owner":"p","inOrderCount30Days":0,"imageInfo":{"imageList":[{"url":"https://img14.360buyimg.com/pop/jfs/t1/227037/18/496/139561/6531e44dF128c97a1/4ddc3970d9541408.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/205588/6/35245/42491/652f7effF63964776/cc40bae91af0de3b.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/230684/17/177/82463/652f7effF4404833b/5672dd780ab304ac.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/142539/17/40618/40023/652f7efeF5b627fee/21a31b930678b11a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/187450/14/39423/56075/652f7efeF9dc2cb68/f1a4a5f4b6bfb37a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/233669/39/126/84547/652f7c67F085f4362/421f5d5ec4484ee7.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/92538/27/29968/63631/652f7c66F70bbc858/9eb2d3fc1c53a101.jpg"}]},"documentInfo":[],"videoInfo":[]}}
                if (failRetry && code == -1 && (msg.contains("sceneId未入参") || msg.contains("sceneId和商品格式不匹配") || msg.contains("数据返回失败【materialId链接无法识别】"))) {
                    // 判断是不是sceneId错误 {"code":-1,"msg":"数据返回失败【(sceneId未入参）或（sceneId和商品格式不匹配）】","data":[]}
                    Integer failBackSceneId = failRetrySceneIdMap.get(sceneId);
                    return doGetJdByUnionidPromotion(apiKey, materialId, unionId, positionId, couponUrl, failBackSceneId, false);
                }
                if (code != 200) {
                    return Result.ERROR(code, msg);
                }
                JdUnionIdPromotion data = jsonObject.getObject("data", JdUnionIdPromotion.class);
                if (data == null) {
                    return Result.ERROR(500, "转换失败");
                }

                return Result.OK(data);
            } catch (Exception e) {
                // 解析异常可能带有整份响应，使用短错误终止，不输出堆栈或进入业务重试。
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "推广接口返回无效的 JSON 数据");
            }
        } catch (Exception e) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "推广接口请求构建失败：" + e.getClass().getSimpleName());
        }
    }

    /**
     * 识别 HTML/XML 等页面正文，避免网关错误页进入搜索参数或 JSON 解析。
     * 仅检查去除空白及 UTF-8 BOM 后的起始标记，不误判 JSON 字符串内部合法的 HTML 内容。
     */
    private boolean isMarkupContent(String content) {
        if (StringUtils.isBlank(content)) {
            return false;
        }
        String value = content.stripLeading();
        if (value.startsWith("\uFEFF")) {
            value = value.substring(1).stripLeading();
        }
        return value.startsWith("<");
    }

    private int getSceneId(String materialId) {
        for (String url : specialSceneIdUrls) {
            if (materialId.contains(url)) {
                return 2;
            }
        }
        return 1;
    }

    /**
     * https://www.dingdanxia.com/doc/100/94
     * 商品ID查询优惠券列表接口,京东/京喜超级搜索接口
     * @param apiKey
     * @param keyword
     * @param positionId
     * @return
     */
    public Result<String> getBestCouponUrl(String apiKey, String keyword, long positionId) {

        // 错误页没有搜索价值，不能通过编码后继续发送给订单侠。
        if (isMarkupContent(keyword)) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "查询内容为 HTML 等无效页面");
        }
        String url = "http://api.tbk.dingdanxia.com/jd/query_goods?apikey=%s&keyword=%s&pid=%d";

        try {
            // 只编码 keyword 的参数值，保留参数分隔符；空格、中文和链接中的 & 不再破坏请求 URI。
            String encodedKeyword = URLEncoder.encode(String.valueOf(keyword), StandardCharsets.UTF_8);
            url = String.format(url, apiKey, encodedKeyword, positionId);
            Result<String> httpResult = FlameHttpService.doGetChecked(url);
            if (!Result.isOK(httpResult)) {
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, httpResult.getMessage());
            }
            String s = httpResult.getResult();
            // 200 状态并不能保证返回业务 JSON；错误页面不解析、不记录正文，也不继续推广请求。
            if (isMarkupContent(s)) {
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "优惠券接口返回 HTML 等无效页面");
            }
            try {
                JSONObject jsonObject = JSONObject.parseObject(s);
                if (jsonObject == null) {
                    return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "优惠券接口未返回有效的 JSON 对象");
                }
                int code = Optional.ofNullable(jsonObject.getInteger("code")).orElse(-1);
                String msg = jsonObject.getString("msg");
                // {"code":200,"msg":"请求成功【success】","total_results":1,"similarSkuList":[],"hotWords":"","data":[{"brandCode":"7606","brandName":"冠能（PRO PLAN）","categoryInfo":{"cid1":6994,"cid1Name":"宠物生活","cid2":6995,"cid2Name":"猫狗主粮","cid3":7003,"cid3Name":"猫干粮"},"comments":460000,"commissionInfo":{"commission":25.8,"commissionShare":15,"couponCommission":20.1,"endTime":1702051199000,"isLock":1,"plusCommissionShare":15,"startTime":1701619200000},"couponInfo":{"couponList":[{"bindType":1,"couponStyle":0,"discount":38,"getEndTime":1702051199000,"getStartTime":1701619200000,"hotValue":0,"isBest":1,"isInputCoupon":1,"link":"https://coupon.jd.com/ilink/couponActiveFront/linkKey/front_index.action?linkKey=AAROH_xIpeffAs_-naABEFoe28bwBKLkhfD01n0hHk9AgJ6238jwsdz__sXV5tDMpUkdepCcexyBB_FYWcEUxaxjSBeMNA&to=https://mall.jd.com/index-1000100237.html","platformType":0,"quota":170,"useEndTime":1702051199000,"useStartTime":1701619200000}]},"deliveryType":1,"eliteType":[3,1000499054,1000498560,1000498461,20],"forbidTypes":[0],"goodCommentsShare":98,"imageInfo":{"imageList":[{"url":"https://img14.360buyimg.com/pop/jfs/t1/223147/4/35283/103578/65687972F0bd876a2/a3609666540b9c2a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/234487/33/4906/108663/6565b371F8b383ea2/02fc9977d03b1a86.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/181521/18/44167/70764/6565b2efF86f2c589/099362a6d8eb06bf.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/197846/34/33962/74463/64eefae1Fe5b319d5/8d3b70ada795d1ff.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/89562/15/37324/100132/64df2a88F789217c8/78d22ea443718809.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/80168/11/26200/61875/6526457aFa34d60ea/030ef2eff932b169.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/6420/16/31392/63285/652645b0F058feb1c/11aa582a84d811f5.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/178638/10/40789/42906/652645d8F6afc5c36/0fb9c0e3f14dc753.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/218475/9/22110/59043/634123aeE2d9d3f59/96f23dae489eeddf.jpg"}],"whiteImage":"https://img14.360buyimg.com/pop/jfs/t1/127328/34/36259/68686/64eeafcdFc67a6297/9f05f39cefcd43fd.png"},"inOrderComm30Days":227931.1,"inOrderCount30Days":10000,"isHot":1,"isJdSale":1,"isOversea":0,"itemId":"MsDxpCw3eBBU3UGhlbKb4c2o_3LZQVebpuKbbMBrvsH","materialUrl":"jingfen.jd.com/detail/MsDxpCw3eBBU3UGhlbKb4c2o_3LZQVebpuKbbMBrvsH.html","owner":"g","pinGouInfo":[],"pingGouInfo":[],"priceInfo":{"lowestCouponPrice":134,"lowestPrice":172,"lowestPriceType":1,"price":172},"shopInfo":{"shopId":1000100237,"shopLabel":"0","shopLevel":4.9,"shopName":"冠能PROPLAN京东自营官方旗舰店"},"skuId":5475198,"skuName":"冠能猫粮成猫鸡肉味2.5kg 挑嘴美毛 新老包装随机发","spuid":5088099,"videoInfo":[]}]}
                if (code != 200) {
                    return Result.ERROR(code, msg);
                }
                JSONArray data = jsonObject.getJSONArray("data");
                if (data == null) {
                    return Result.ERROR(500, "转换失败");
                }
                if (data.isEmpty()) {
                    return Result.ERROR(404, "无优惠券");
                }
                // 获取第一个sku的商品的券
                JSONObject couponInfo = data.getJSONObject(0).getJSONObject("couponInfo");
                if (couponInfo == null || couponInfo.get("couponList") == null) {
                    return Result.ERROR(404, "无优惠券");
                }

                // 如果没有bestCoupon,则取第一个
                String couponUrl = "";
                JSONArray couponList = couponInfo.getJSONArray("couponList");
                for (int i = 0; i < couponList.size(); i++) {
                    JSONObject coupon = couponList.getJSONObject(i);
                    if (coupon == null) {
                        continue;
                    }
                    Integer isBest = coupon.getInteger("isBest");
                    if (isBest != null && isBest == 1) {
                        couponUrl = coupon.getString("link");
                        break;
                    }
                    if (StringUtils.isBlank(couponUrl)) {
                        couponUrl = coupon.getString("link");
                    }
                }

                if (StringUtils.isBlank(couponUrl)) {
                    return Result.ERROR(404, "无优惠券");
                }

                return Result.OK(couponUrl);
            } catch (Exception e) {
                // 解析异常可能带有整份响应，使用短错误终止，不输出堆栈或进入业务重试。
                return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "优惠券接口返回无效的 JSON 数据");
            }
        } catch (Exception e) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "优惠券接口请求构建失败：" + e.getClass().getSimpleName());
        }
    }

    /**
     *
     * https://www.dingdanxia.com/doc/292/94
     * 通过unionId获取京东商品链接/活动链接/店铺链接【转链】【升级版】
     *
     * @param apiKey
     * @param materialId 推广物料url，例如活动链接、商品链接、联盟链接（包含微信shortlink形式）、联盟商品ID（itemId）、联盟商品链接（jingfen.jd.com/detail/{itemId}.html）等；单品转链时，sceneId=2时支持入参京东主站商品ID、京东商品链接（包含3.cn单品链接）；其他场景仅支持入参联盟商品ID、联盟商品链接。非单品转链不影响。
     * @param unionId
     * @param positionId
     * @return
     */
    public Result<String> getUrlPrivilege(String apiKey, String materialId, long unionId, long positionId) {
        String url = "http://api.tbk.dingdanxia.com/jd/url_privilege";

        try {

            Map<String, Object> params = new HashMap<>();
            params.put("apikey", apiKey);
            params.put("materialId", materialId);
            params.put("unionId", unionId);
            params.put("positionId", positionId);
            params.put("sceneId", 2);

            String s = FlameHttpService.doPost(url, JsonUtils.toJSONString(params));
            // {"code":-1,"msg":"数据返回失败【materialId链接无法识别】","data":[]}
            if (StringUtils.isBlank(s)) {
                return Result.ERROR(500, "转换失败");
            }
            try {
                JSONObject jsonObject = JSONObject.parseObject(s);
                if (jsonObject == null) {
                    return Result.ERROR(500, "转换失败");
                }
                int code = Optional.ofNullable(jsonObject.getInteger("code")).orElse(-1);
                String msg = jsonObject.getString("msg");
                // {"code":200,"msg":"请求成功【success】","total_results":1,"similarSkuList":[],"hotWords":"","data":[{"brandCode":"7606","brandName":"冠能（PRO PLAN）","categoryInfo":{"cid1":6994,"cid1Name":"宠物生活","cid2":6995,"cid2Name":"猫狗主粮","cid3":7003,"cid3Name":"猫干粮"},"comments":460000,"commissionInfo":{"commission":25.8,"commissionShare":15,"couponCommission":20.1,"endTime":1702051199000,"isLock":1,"plusCommissionShare":15,"startTime":1701619200000},"couponInfo":{"couponList":[{"bindType":1,"couponStyle":0,"discount":38,"getEndTime":1702051199000,"getStartTime":1701619200000,"hotValue":0,"isBest":1,"isInputCoupon":1,"link":"https://coupon.jd.com/ilink/couponActiveFront/linkKey/front_index.action?linkKey=AAROH_xIpeffAs_-naABEFoe28bwBKLkhfD01n0hHk9AgJ6238jwsdz__sXV5tDMpUkdepCcexyBB_FYWcEUxaxjSBeMNA&to=https://mall.jd.com/index-1000100237.html","platformType":0,"quota":170,"useEndTime":1702051199000,"useStartTime":1701619200000}]},"deliveryType":1,"eliteType":[3,1000499054,1000498560,1000498461,20],"forbidTypes":[0],"goodCommentsShare":98,"imageInfo":{"imageList":[{"url":"https://img14.360buyimg.com/pop/jfs/t1/223147/4/35283/103578/65687972F0bd876a2/a3609666540b9c2a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/234487/33/4906/108663/6565b371F8b383ea2/02fc9977d03b1a86.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/181521/18/44167/70764/6565b2efF86f2c589/099362a6d8eb06bf.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/197846/34/33962/74463/64eefae1Fe5b319d5/8d3b70ada795d1ff.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/89562/15/37324/100132/64df2a88F789217c8/78d22ea443718809.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/80168/11/26200/61875/6526457aFa34d60ea/030ef2eff932b169.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/6420/16/31392/63285/652645b0F058feb1c/11aa582a84d811f5.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/178638/10/40789/42906/652645d8F6afc5c36/0fb9c0e3f14dc753.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/218475/9/22110/59043/634123aeE2d9d3f59/96f23dae489eeddf.jpg"}],"whiteImage":"https://img14.360buyimg.com/pop/jfs/t1/127328/34/36259/68686/64eeafcdFc67a6297/9f05f39cefcd43fd.png"},"inOrderComm30Days":227931.1,"inOrderCount30Days":10000,"isHot":1,"isJdSale":1,"isOversea":0,"itemId":"MsDxpCw3eBBU3UGhlbKb4c2o_3LZQVebpuKbbMBrvsH","materialUrl":"jingfen.jd.com/detail/MsDxpCw3eBBU3UGhlbKb4c2o_3LZQVebpuKbbMBrvsH.html","owner":"g","pinGouInfo":[],"pingGouInfo":[],"priceInfo":{"lowestCouponPrice":134,"lowestPrice":172,"lowestPriceType":1,"price":172},"shopInfo":{"shopId":1000100237,"shopLabel":"0","shopLevel":4.9,"shopName":"冠能PROPLAN京东自营官方旗舰店"},"skuId":5475198,"skuName":"冠能猫粮成猫鸡肉味2.5kg 挑嘴美毛 新老包装随机发","spuid":5088099,"videoInfo":[]}]}
                if (code != 200) {
                    return Result.ERROR(code, msg);
                }
                JSONArray data = jsonObject.getJSONArray("data");
                if (data == null) {
                    return Result.ERROR(500, "转换失败");
                }
                // 获取第一个sku的商品的券
                JSONObject couponInfo = data.getJSONObject(0).getJSONObject("couponInfo");
                if (couponInfo == null || couponInfo.get("couponList") == null) {
                    return Result.ERROR(404, "无优惠券");
                }

                // 如果没有bestCoupon,则取第一个
                String couponUrl = "";
                JSONArray couponList = couponInfo.getJSONArray("couponList");
                for (int i = 0; i < couponList.size(); i++) {
                    JSONObject coupon = couponList.getJSONObject(i);
                    if (coupon == null) {
                        continue;
                    }
                    Integer isBest = coupon.getInteger("isBest");
                    if (isBest != null && isBest == 1) {
                        couponUrl = coupon.getString("link");
                        break;
                    }
                    if (StringUtils.isBlank(couponUrl)) {
                        couponUrl = coupon.getString("link");
                    }
                }

                if (StringUtils.isBlank(couponUrl)) {
                    return Result.ERROR(404, "无优惠券");
                }

                return Result.OK(couponUrl);
            } catch (Exception e) {
                log.error("转换异常! keyword:{}", materialId, e);
            }
        } catch (Exception e) {
            log.error("转换异常!! keyword:{}", materialId, e);
        }

        return Result.ERROR(500, "转换失败");
    }

    /**
     * 淘宝客高佣转链api（淘口令版）
     * @param apikey 接口秘钥，请登录后台获取
     * @param tkl 淘口令，支持传入包含口令的整个文案，但最好是直接传一个口令
     * @param pid 淘宝联盟推广位pid，必须为在本平台授权淘宝账号下的pid，否则无效。如不传该参数则默认走后台填写的pid
     */
//    public void tklPrivilege(String apikey, String tkl, String pid) {
//        String url = "http://api.tbk.dingdanxia.com/tbk/tkl_privilege";
//
//        Map<String, Object> params = new HashMap<>();
//        params.put("apikey", apikey);
//        params.put("tkl", tkl);
//        params.put("pid", pid);
//        params.put("tpwd", true);
//
//        flameHttpService.doPost(url, JsonUtils.toJSONString(params));
//    }

    /**
     * 淘宝客高佣转链api（商品id版）
     * @param apikey 接口秘钥，请登录后台获取
     * @param id 商品id
     * @param pid 淘宝联盟推广位pid，必须为在本平台授权淘宝账号下的pid，否则无效。如不传该参数则默认走后台填写的pid
     */
    public Result<JSONObject> idPrivilege(String apikey, String id, String pid) {
        String url = "http://api.tbk.dingdanxia.com/tbk/id_privilege";

        Map<String, Object> params = new HashMap<>();
        params.put("apikey", apikey);
        params.put("id", id);
        params.put("pid", pid);
        params.put("tpwd", true);

        String s = FlameHttpService.doPost(url, JsonUtils.toJSONString(params));
        // {"code":-1,"msg":"数据返回失败【materialId链接无法识别】","data":[]}
        if (StringUtils.isBlank(s)) {
            return Result.ERROR(500, "转换失败");
        }
        try {
            JSONObject jsonObject = JSONObject.parseObject(s);
            if (jsonObject == null) {
                return Result.ERROR(500, "转换失败");
            }
            int code = Optional.ofNullable(jsonObject.getInteger("code")).orElse(-1);
            String msg = jsonObject.getString("msg");
            // {"code":200,"msg":"请求成功【success】","data":{"shortURL":"https://u.jd.com/0Q1Qhqo","note":"","is_coupon":0,"couponInfo":[],"commissionInfo":{"commission":42.54,"commissionShare":11.5,"couponCommission":42.54,"endTime":1699027199000,"isLock":1,"plusCommissionShare":11.5,"startTime":1697731200000},"priceInfo":{"lowestCouponPrice":369.9,"lowestPrice":369.9,"lowestPriceType":4,"price":399.9},"pinGouInfo":[],"shopInfo":{"afsFactorScoreRankGrade":"低","afterServiceScore":"3.90","commentFactorScoreRankGrade":"高","logisticsFactorScoreRankGrade":"高","logisticsLvyueScore":"4.30","scoreRankRate":"84.02","shopId":10542949,"shopLabel":"1","shopLevel":5,"shopName":"阿飞和巴弟旗舰店","userEvaluateScore":"4.70"},"skuName":"阿飞和巴弟【11.11预售狂欢】E76kids幼猫粮套餐 E76kids猫粮  4袋","skuId":10088555250634,"owner":"p","inOrderCount30Days":0,"imageInfo":{"imageList":[{"url":"https://img14.360buyimg.com/pop/jfs/t1/227037/18/496/139561/6531e44dF128c97a1/4ddc3970d9541408.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/205588/6/35245/42491/652f7effF63964776/cc40bae91af0de3b.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/230684/17/177/82463/652f7effF4404833b/5672dd780ab304ac.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/142539/17/40618/40023/652f7efeF5b627fee/21a31b930678b11a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/187450/14/39423/56075/652f7efeF9dc2cb68/f1a4a5f4b6bfb37a.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/233669/39/126/84547/652f7c67F085f4362/421f5d5ec4484ee7.jpg"},{"url":"https://img14.360buyimg.com/pop/jfs/t1/92538/27/29968/63631/652f7c66F70bbc858/9eb2d3fc1c53a101.jpg"}]},"documentInfo":[],"videoInfo":[]}}
            if (code != 200) {
                return Result.ERROR(code, msg);
            }

            return Result.OK(jsonObject);
        } catch (Exception e) {
            log.error("转换异常! id:{}", id, e);
        }

        return Result.ERROR(500, "转换失败");
    }

    public static String urlProcessing(String url) {
        if (StringUtils.isBlank(url)) {
            return url;
        }
        // 如果是item.jd.com，后面带有参数，统一吃掉
        if (url.contains("https://item.jd.com/")) {
            // 找到html后面的参数
            int indexOf = url.indexOf("html?");
            if (indexOf > 0) {
                url = url.substring(0, indexOf + 4);
            }
        } else if (url.contains("shop.m.jd.com/shop/home")) {
            // 获取后面的参数
            Map<String, String> map = UrlUtils.getParametersWithSpilt(url);
            if (MapUtil.isNotEmpty(map) && map.get("shopId") != null) {
                int i = StringUtils.indexOf(url, "?");
                String substring = StringUtils.substring(url, 0, i);
                url = substring + "?shopId=" + map.get("shopId");
            }
        }

        return url;
    }

    public static void main(String[] args) {
        String url = "https://shop.m.jd.com/shop/home?shopId=1000093453&utm_user=plusmember&ad_od=share&gx=RnAonzYfPWqNntoRqMgmGec&gxd=RnAoxjRYb2WNzs4XrNd1XoyMymDdlZ5RSD-ZIq1vhGIvBabW3ZloGs2FFeMQP6I&cu=true&utm_source=lianmeng__10__www.linkstars.com&utm_medium=tuiguang&utm_campaign=t_1000089893_156_0_184__1c5668b3abf7520c&utm_term=d2d73dc7a12a4f029e69e31e94a618a6\n";
        System.out.println(urlProcessing(url));
    }
}

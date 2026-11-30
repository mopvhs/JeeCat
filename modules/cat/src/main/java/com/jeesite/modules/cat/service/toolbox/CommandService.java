package com.jeesite.modules.cat.service.toolbox;

import cn.hutool.json.JSONUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.core.type.TypeReference;
import com.jeesite.common.codec.EncodeUtils;
import com.jeesite.common.codec.Md5Utils;
import com.jeesite.common.collect.MapUtils;
import com.jeesite.common.lang.NumberUtils;
import com.jeesite.common.lang.StringUtils;
import com.jeesite.common.utils.JsonUtils;
import com.jeesite.common.utils.UrlUtils;
import com.jeesite.common.web.Result;
import com.jeesite.modules.cat.cache.CacheService;
import com.jeesite.modules.cat.dao.MaocheAlimamaUnionProductDao;
import com.jeesite.modules.cat.entity.MaocheAlimamaUnionProductDO;
import com.jeesite.modules.cat.entity.MaocheProductV2DO;
import com.jeesite.modules.cat.enums.SaleStatusEnum;
import com.jeesite.modules.cat.helper.ProductValueHelper;
import com.jeesite.modules.cat.service.CsOpLogService;
import com.jeesite.modules.cat.service.FlameHttpService;
import com.jeesite.modules.cat.service.MaocheAlimamaUnionProductService;
import com.jeesite.modules.cat.service.MaocheProductV2Service;
import com.jeesite.modules.cat.service.OkHttpService;
import com.jeesite.modules.cat.service.cg.CgUnionProductService;
import com.jeesite.modules.cat.service.cg.third.DingDanXiaApiService;
import com.jeesite.modules.cat.service.cg.third.DwzApiService;
import com.jeesite.modules.cat.service.cg.third.dto.DwzShortUrlDetail;
import com.jeesite.modules.cat.service.cg.third.dto.JdUnionIdPromotion;
import com.jeesite.modules.cat.service.cg.third.dto.ShortUrlDetail;
import com.jeesite.modules.cat.service.cg.third.tb.TbApiService;
import com.jeesite.modules.cat.service.cg.third.tb.dto.CommandResponseV2;
import com.jeesite.modules.cat.service.cg.third.tb.dto.GeneralConvertResp;
import com.jeesite.modules.cat.service.message.DingDingService;
import com.jeesite.modules.cat.service.toolbox.dto.CommandContext;
import com.jeesite.modules.cat.service.toolbox.dto.CommandDTO;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.springframework.stereotype.Component;
import org.jsoup.Jsoup;

import javax.annotation.Resource;
import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 口令接口
 */
@Slf4j
@Component
public class CommandService {

    @Resource
    private CgUnionProductService cgUnionProductService;

    @Resource
    private DingDanXiaApiService dingDanXiaApiService;

    @Resource
    private TbApiService tbApiService;

    @Resource
    private CsOpLogService csOpLogService;

    @Resource
    private CacheService cacheService;

    @Resource
    private MaocheProductV2Service maocheProductV2Service;

    @Resource
    private MaocheAlimamaUnionProductDao maocheAlimamaUnionProductDao;

    @Resource
    private MaocheAlimamaUnionProductService maocheAlimamaUnionProductService;

    @Resource
    private DwzApiService dwzApiService;

    // 淘宝
//    public static Pattern tb = Pattern.compile("\\((.*?)\\)\\/|\\/(.*?)\\/\\/");
//    public static Pattern tb = Pattern.compile("\\((.*?)\\)\\/|\\/(.*?)\\/\\/|\\$(.*?)\\$://|\\$(.*?)\\)|\\¥(.*?)\\¥");
    // 淘口令兼容半角 ¥ 和全角 ￥，保留其他既有口令格式。
    public static Pattern tb = Pattern.compile("\\((.*?)\\)\\/|\\/(.*?)\\/\\/|\\$(.*?)\\$://|\\$(.*?)\\)|[¥￥](.*?)[¥￥]|/[a-z A-Z 0-9]{6,}/");

    // 京东
    public static Pattern jd = Pattern.compile("(http|https):\\/\\/[a-zA-Z0-9-\\.]+\\.[a-z]{2,}(\\/\\S*)");

    public static Pattern url = Pattern.compile("https?:\\/\\/[^\\s]+|[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}[\\/?]*[^\\s]*");

    public Result<CommandDTO> exchangeCommand(String content, String type) {
        if (StringUtils.isBlank(content) || StringUtils.isBlank(type)) {
            return Result.ERROR(500, "参数不能为空");
        }

        CommandContext context = new CommandContext();
        context.setContent(content);
        // 淘宝
        if ("tb".equals(type)) {
            return doExchangeTb(context);
        }

        if ("jd".equals(type) || "dwz".equals(type)) {
            return doDwz(context);
        }

        return Result.OK(null);
    }

    public Result<CommandDTO> doDwz(CommandContext context) {

        Result<CommandDTO> exchangeJd = doExchangeJd(context);
        if (!Result.isOK(exchangeJd)) {
            return exchangeJd;
        }
        CommandDTO data = exchangeJd.getResult();
        data.setShortUrlDetailMap(context.getShortUrlDetailMap());

        String jdResultContent = data.getContent();
        if (StringUtils.isBlank(jdResultContent)) {
            return Result.ERROR(500, "参数不能为空");
        }

        // 判断是否支持 dwz
        matchDwzUrl(context);

        for (ShortUrlDetail detail : context.listShortDetails()) {
            if (!detail.isSupportDwz() || StringUtils.isBlank(detail.getSupportDwzUrl())) {
                continue;
            }

            long startTime = System.currentTimeMillis();
            String oriUrl = detail.getSupportDwzUrl();
            // 获取短地址md5
            String shortUrl = getDwzByUrl(oriUrl);
            if (StringUtils.isBlank(shortUrl)) {
                continue;
            }

            // 短网址时间
            detail.setDwzTs(System.currentTimeMillis() - startTime);
            detail.addExchangeLog(shortUrl);
            detail.setReplaceUrl(shortUrl);
            detail.setApiRes(true);
            jdResultContent = jdResultContent.replace(oriUrl, shortUrl);
        }

        data.setContent(jdResultContent);
        context.setResContent(jdResultContent);
        if (data.getProducts() == null) {
            data.setProducts(new ArrayList<>());
        }
        exchangeJd.setCode(200);
        exchangeJd.setSuccess(true);
        return exchangeJd;
    }

    /**
     * 获取短地址
     * @param url
     * @return
     */
    public String getDwzByUrl(String url) {
        if (StringUtils.isBlank(url)) {
            return null;
        }
        // 获取短地址md5
        String key = "dwz_" + Md5Utils.md5(url);
        String shortUrl = cacheService.get(key);
        if (StringUtils.isBlank(shortUrl)) {
            Result<DwzShortUrlDetail> rpcRes = dwzApiService.shortUrl(url, false);
            if (rpcRes.isSuccess() && rpcRes.getResult() != null && StringUtils.isNotBlank(rpcRes.getResult().getShortUrl())) {
                shortUrl = rpcRes.getResult().getShortUrl();
                cacheService.setWithExpireTime(key, shortUrl, (int) TimeUnit.DAYS.toSeconds(7));
            }
        }

        return shortUrl;
    }

    /**
     * 匹配是否支持短网址转换
     * @param context
     */
    private void matchDwzUrl(CommandContext context) {
        if (context == null || MapUtils.isEmpty(context.getShortUrlDetailMap())) {
            return;
        }

        List<String> containUrls = new ArrayList<>();
        containUrls.add("coupon.m.jd.com");
        containUrls.add("pro.m.jd.com");
        containUrls.add("h5static.m.jd.com");
        containUrls.add("shopmember.m.jd.com");
        containUrls.add("coupon.jd.com");
        containUrls.add("activities.m.jd.com");

        List<ShortUrlDetail> shortDetails = context.listShortDetails();
        for (ShortUrlDetail detail : shortDetails) {
            String checkUrl = detail.getContentUrl();
            if (StringUtils.isNotBlank(detail.getReplaceUrl())) {
                checkUrl = detail.getReplaceUrl();
            }
            if (!checkUrl.contains("http")) {
                continue;
            }
            try {
                URL url = new URL(checkUrl);
                String host = url.getHost();

                if (containUrls.contains(host)) {
                    detail.setSupportDwz(true);
                    detail.setSupportDwzUrl(checkUrl);
                }
            } catch (Exception e) {
                log.error("短地址转换失败", e);
            }
        }
    }

    private Result<CommandDTO> doExchangeTb(CommandContext context) {
        if (StringUtils.isBlank(context.getContent())) {
            return Result.ERROR(500, "参数不能为空");
        }

        // https://www.veapi.cn/apidoc/taobaolianmeng/283
        Map<String, Object> objectMap = new HashMap<>();
//        objectMap.put("detail", 2);
//        objectMap.put("deepcoupon", 2);
        String content = context.getContent();
        String redisKey = Md5Utils.md5(content) + "_v2";
        String redisValue = cacheService.get(redisKey);
        if (StringUtils.isNotBlank(redisValue)) {
            return JsonUtils.toReferenceType(redisValue, new TypeReference<Result<CommandDTO>>() {
            });
        }

        Result<GeneralConvertResp> response = tbApiService.generalConvert(content, objectMap);
        // 日志记录
//        csOpLogService.addLog("tb", "doExchangeTb", "tb_command", "maoche", "tb转链",
//                content, JsonUtils.toJSONString(response));
        CommandDTO commandDTO = new CommandDTO();
        if (Result.isOK(response)) {
            GeneralConvertResp data = response.getResult();
            GeneralConvertResp.ItemBasicInfo itemBasicInfo = data.getItemBasicInfo();
            GeneralConvertResp.PricePromotionInfo pricePromotionInfo = data.getPricePromotionInfo();
            Matcher matcher = tb.matcher(content);
            String replaceAll = content;
            if (matcher.find()) {
                String match = matcher.group();
                replaceAll = StringUtils.replace(content, match, data.getTbkPwd());
            } else {
                replaceAll = data.getTbkPwd();
            }

            commandDTO.setContent(replaceAll);
            List<CommandDTO.Product> products = new ArrayList<>();
            CommandDTO.Product product = new CommandDTO.Product();

            product.setCommand(data.getTbkPwd());
            if (StringUtils.isNotBlank(data.getCouponShortUrl())) {
                product.setCouponUrls(Collections.singletonList(data.getCouponShortUrl()));
                product.setCouponUrl(data.getCouponShortUrl());
            }
            CommandDTO.Item item = new CommandDTO.Item();
            if (data.getItemBasicInfo() != null) {
                String itemUrlFormat = "https://uland.taobao.com/item/edetail?id=%s";
                product.setItemUrl(String.format(itemUrlFormat, data.getItemId()));

                item.setImage(itemBasicInfo.getPictUrl());

                // 券后价
                long promotionPrice = ProductValueHelper.calVeApiPromotionPrice(JSONObject.parseObject(JsonUtils.toJSONString(data)));
                item.setReservePrice(promotionPrice);

                item.setOriginalPrice(new BigDecimal(pricePromotionInfo.getReservePrice()).multiply(new BigDecimal(100)).longValue());
//            item.setShopDsr(NumberUtils.toLong(data.getShopDsr()));
                // 接口升级为detail=2之后，shopDsr字段被移除
                item.setShopDsr(0L);
                item.setVolume(NumberUtils.toLong(itemBasicInfo.getVolume()));
                item.setNumIid(data.getItemId());
                item.setTitle(itemBasicInfo.getTitle());
                item.setCommissionRate(new BigDecimal(data.getCommissionRate()).multiply(new BigDecimal(100)).longValue());
                item.setShopTitle(itemBasicInfo.getShopTitle());

                String numIid = data.getItemId();
                // XgBGorXFGtXxwmvX5BT0oYcAUg-yz3oeZi6a2bapxdcyb
                String[] idArr = StringUtils.split(numIid, "-");
                String itemId = idArr[1];
                MaocheProductV2DO unionProductDO = maocheProductV2Service.getProduct(itemId, "NORMAL");
                if (unionProductDO != null) {
                    Long uiid = unionProductDO.getProductId();
                    item.setId(uiid);
                }

            } else {
                item.setImage("");
                // 券后价
                item.setReservePrice(0L);
                item.setOriginalPrice(0L);
                item.setShopDsr(0L);
                item.setVolume(0L);
                item.setNumIid(data.getTbkPwd());
                item.setTitle(data.getCpsFullTpwd());
                item.setCommissionRate(0L);
                item.setShopTitle("");
            }

            product.setItem(item);
            products.add(product);
            commandDTO.setProducts(products);
            Result<CommandDTO> result = Result.OK(commandDTO);
            if (item.getId() != null) {
                cacheService.setWithExpireTime(redisKey, JsonUtils.toJSONString(result), 600);
            }
            return result;
        }
        String message = response.getMessage();
        // 产品或活动转链失败，请检查参数。高佣转链提示 :  该宝贝已下架或非淘客宝贝
        if (message.contains("该商品已下架或非淘宝联盟") || message.contains("该宝贝已下架或非淘客宝贝")) {
            // 判断是否是库内商品，是的话直接下架
            // 判断是否是商品的itemId
            String[] split = StringUtils.split(content, "-");
            if (split.length == 2) {
                // 插叙是否再在库内
                String itemId = split[1];
                MaocheProductV2DO unionProductDO = maocheProductV2Service.getProduct(itemId, "NORMAL");
                if (unionProductDO != null) {
                    // 执行下架
                    List<Long> productIds = Collections.singletonList(unionProductDO.getProductId());
                    int auditStatus = maocheAlimamaUnionProductDao.updateSaleStatus(productIds,
                            SaleStatusEnum.AUTO_OFF_SHELF.getStatus(),
                            null);

                    if (auditStatus > 0) {
                        // 重新查一次数据库
                        List<MaocheAlimamaUnionProductDO> productDOs = maocheAlimamaUnionProductService.listByIds(productIds);
                        cgUnionProductService.indexEs(productDOs, 10);
                    }
                    String msgFormat = "{} \n 口令获取商品失效，自动下架：{}, 下架结果：{}";
                    DingDingService.sendParseDingDingMsg(msgFormat, 1, content, JSONUtil.toJsonStr(response), auditStatus);
                }
            }
        }

        String msgFormat = "{} \n 转链结果：{}";
        DingDingService.sendParseDingDingMsg(msgFormat, 1, content, JSONUtil.toJsonStr(response));

        return Result.ERROR(response.getCode(), response.getMessage());
    }

    /**
     * 转换文案中的京东链接，并兼容实际指向淘宝或快站的中间页链接。
     * <p>处理流程：提取链接 → 逐个重定向/转链/回退 → 汇总正文和商品。
     * 任一链接最终未匹配成功即停止整单，已完成的正文替换和详情写入不回滚。
     * 成功后由 doDwz 继续执行支持域名的短网址转换，本方法不负责生成 dwz 短链。</p>
     *
     * @param context 原始文案及处理上下文；链接详情实时写入，结果正文在正常收尾时写入
     * @return 参数/提取失败返回 500，业务转链失败返回 401，上游异常返回 20012 禁止外层重试；均保留适用的部分结果
     */
    private Result<CommandDTO> doExchangeJd(CommandContext context) {
        if (context == null || StringUtils.isBlank(context.getContent())) {
            return Result.ERROR(500, "参数不能为空");
        }

        String content = context.getContent();
        Map<String, ShortUrlDetail> shortUrlDetailMap = extractJdUrlDetails(context);
        if (MapUtils.isEmpty(shortUrlDetailMap)) {
            context.addErrors("未匹配到需要转链的地址");
            return Result.ERROR(500, "分析需要替换的链接失败");
        }

        // 每条链接独立判定成功；失败即退出，因此循环正常结束时最后一条的状态代表整单状态。
        boolean match = false;
        int failureCode = 401;
        // 记录进入京东失败分支的原始链接，回退成功也不从提示中移除。
        StringBuilder errorMsg = new StringBuilder();
        List<CommandDTO.Product> products = new ArrayList<>();
        for (Map.Entry<String, ShortUrlDetail> entry : shortUrlDetailMap.entrySet()) {
            JdLinkExchange exchange = new JdLinkExchange(entry.getKey(), entry.getValue(), content);
            exchangeJdLink(exchange);
            content = exchange.content;
            match = exchange.matched;
            if (StringUtils.isNotBlank(exchange.failureReason)) {
                // 解析/HTTP 异常直接终止，向调用方说明原因，正文中保留该链接原样。
                failureCode = FlameHttpService.UPSTREAM_FAILURE_CODE;
                context.addErrors(exchange.failureReason);
                errorMsg.append(entry.getKey()).append("：").append(exchange.failureReason).append("\n");
            } else if (exchange.jdFailed) {
                errorMsg.append(entry.getKey()).append("\n");
            }
            if (exchange.product != null) {
                products.add(exchange.product);
            }
            if (!match) {
                break;
            }
        }

        context.setResContent(content);
        return buildJdExchangeResult(content, match, products, errorMsg, failureCode);
    }

    /**
     * 按换行拆分文案，每行只提取正则匹配到的第一个链接，并初始化转链日志。
     * 重复链接以原始 URL 为键去重，正文替换时仍会替换全部同值 URL。
     * 沿用 HashMap，不保证按文案出现顺序处理；改成有序容器会影响失败前已处理的链接集合。
     *
     * @param context 保存新建的详情 Map，供后续转链及调用方读取
     * @return 原始 URL 到详情对象的映射；无匹配时返回空 Map
     */
    private Map<String, ShortUrlDetail> extractJdUrlDetails(CommandContext context) {
        Map<String, ShortUrlDetail> details = new HashMap<>();
        context.setShortUrlDetailMap(details);
        String[] lines = StringUtils.split(context.getContent(), "\n");
        for (String line : lines) {
            Matcher matcher = jd.matcher(line);
            if (matcher.find()) {
                String url = matcher.group();
                ShortUrlDetail detail = new ShortUrlDetail();
                detail.setContentUrl(url);
                detail.addExchangeLog(url);
                details.put(url, detail);
            }
        }
        return details;
    }

    /**
     * 处理单个链接：先重定向，再优惠券直通，否则请求京东接口，失败后尝试中间页回退。
     * 正文、匹配状态和京东商品写入 exchange；接口结果、错误和日志写入原详情对象。
     * 此方法的提前返回只结束当前链接，外层根据 matched 决定继续下一条还是终止整单。
     *
     * @param exchange 本次链接的独立状态，matched 初始为 false
     */
    private void exchangeJdLink(JdLinkExchange exchange) {
        ShortUrlDetail detail = exchange.detail;
        long startTime = System.currentTimeMillis();
        Result<String> redirectRes = getRedirectUrl(exchange.url, null);
        if (redirectRes != null) {
            // 无需重定向时成功结果可为空，继续使用原地址；只有解析失败才终止。
            if (!redirectRes.isSuccess()) {
                failJdLink(exchange, redirectRes.getMessage(), startTime);
                return;
            }
            exchange.redirectUrl = redirectRes.getResult();
            detail.addExchangeLog(redirectRes.getMessage());
        }

        exchange.searchUrl = Optional.ofNullable(exchange.redirectUrl).orElse(exchange.url);
        detail.setSearchUrl(exchange.searchUrl);
        // 京东优惠券地址直接透传：视为成功，但不生成商品，也不记录当前链接耗时。
        if (exchange.searchUrl.contains("coupon.m.jd.com")) {
            exchange.matched = true;
            detail.setApiRes(true);
            detail.setReplaceUrl(exchange.searchUrl);
            detail.addExchangeLog(exchange.searchUrl);
            exchange.content = exchange.content.replace(exchange.url, exchange.searchUrl);
            return;
        }

        Result<JdUnionIdPromotion> result = requestJdPromotion(exchange);
        if (result != null && result.getCode() == FlameHttpService.UPSTREAM_FAILURE_CODE) {
            // 上游 HTTP/解析异常不重试、不走淘宝或快站回退，也不用重定向地址替换正文。
            failJdLink(exchange, result.getMessage(), startTime);
            return;
        }
        String apiError = null;
        if (Result.isOK(result)) {
            JdUnionIdPromotion promotion = result.getResult();
            detail.setApiRes(true);
            detail.setReplaceUrl(promotion.getShortURL());
            detail.addExchangeLog(promotion.getShortURL());
            detail.setPromotion(promotion);
            exchange.content = exchange.content.replace(exchange.url, promotion.getShortURL());
            exchange.matched = true;
            exchange.product = buildJdProduct(promotion);
            // 原流程在无商品时直接处理下一链接，不记录耗时。
            if (exchange.product == null) {
                return;
            }
        } else {
            // URL 已保存在详情字段，短原因不拼链接，避免长地址遮住实际错误。
            apiError = "订单侠搜索失败：" + (result == null ? "接口未返回结果" : result.getMessage());
            exchangeRedirectFallback(exchange);
            if (StringUtils.isNotBlank(exchange.failureReason)) {
                failJdLink(exchange, exchange.failureReason, startTime);
                return;
            }
            // 即使淘宝回退成功，也保留原有的京东失败提示。
            exchange.jdFailed = true;
        }

        // apiRes 表示是否曾有接口成功，和最终 matched 不等价：多口令部分成功后仍可能整条失败。
        // 沿用旧规则，只有详情未标记接口成功时，才写入订单侠错误。
        if (BooleanUtils.isNotTrue(detail.getApiRes()) && StringUtils.isNotBlank(apiError)) {
            detail.setErrorMsg(apiError);
        }
        detail.setTs(System.currentTimeMillis() - startTime);
    }

    /**
     * 记录会终止整单的上游失败，保留当前原链接和此前已成功替换的正文。
     * 错误原因不含响应 HTML，供详情、整单结果及调用方上下文共同使用。
     */
    private void failJdLink(JdLinkExchange exchange, String reason, long startTime) {
        exchange.matched = false;
        exchange.failureReason = reason;
        exchange.detail.setApiRes(false);
        exchange.detail.setErrorMsg(reason);
        exchange.detail.addExchangeLog(reason);
        exchange.detail.setTs(System.currentTimeMillis() - startTime);
    }

    /**
     * 请求京东推广链接，正常业务失败后沿用一次重试；已识别的淘宝地址跳过京东请求。
     * HTTP 错误、超时、无效响应和重试时的重定向解析失败均直接返回，不再请求京东接口。
     *
     * @param exchange 可更新本次搜索地址和重定向地址；详情中的 searchUrl 保留首次搜索地址
     * @return 京东转换结果；淘宝地址返回 304，快站缺少 SKU 的成功结果改为失败，以进入回退流程
     */
    private Result<JdUnionIdPromotion> requestJdPromotion(JdLinkExchange exchange) {
        Result<JdUnionIdPromotion> result;
        if (needAnalysisTbUrl(exchange.searchUrl)) {
            result = Result.ERROR(304, "淘客链接");
        } else {
            result = dingDanXiaApiService.jdByUnionidPromotionWithCoupon("8On9yn1NtuJhyTMHzkz5p83YtGyXGnB6", exchange.searchUrl, 1002248572L, 3100684498L);
            List<String> retryDomains = new ArrayList<>();
            retryDomains.add("3.cn");
            retryDomains.add("m.cute-cat.cn");
            if (result != null && result.getCode() == FlameHttpService.UPSTREAM_FAILURE_CODE) {
                return result;
            }
            if (!Result.isOK(result)) {
                Result<String> redirectRes = getRedirectUrl(exchange.searchUrl, retryDomains);
                if (redirectRes != null) {
                    // 成功但无重定向地址时仍需沿用搜索地址完成业务重试。
                    if (!redirectRes.isSuccess()) {
                        return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, redirectRes.getMessage());
                    }
                    // 成功返回但结果为 null 时仍覆盖旧重定向值；搜索地址则仍保留旧值。
                    // 不能改成仅非空才赋值，否则会改变后续是否进入重定向回退分支。
                    exchange.redirectUrl = redirectRes.getResult();
                    exchange.searchUrl = Optional.ofNullable(exchange.redirectUrl).orElse(exchange.searchUrl);
                    exchange.detail.addExchangeLog("转链时候后重试获取结果:" + redirectRes.getMessage());
                }
                result = dingDanXiaApiService.jdByUnionidPromotionWithCoupon("8On9yn1NtuJhyTMHzkz5p83YtGyXGnB6", exchange.searchUrl, 1002248572L, 3100684498L);
            }
        }
        // 快站仅返回推广链接但没有 SKU 时，继续按中间页解析，不能直接当作京东商品转链成功。
        if (Result.isOK(result) && StringUtils.isNotBlank(exchange.redirectUrl)
                && exchange.redirectUrl.contains(".kuaizhan.com")) {
            JdUnionIdPromotion promotion = result.getResult();
            if (StringUtils.isBlank(promotion.getSkuId())) {
                result.setSuccess(false);
            }
        }
        return result;
    }

    /**
     * 京东转换失败后的补救入口，仅在存在非空重定向地址时处理。
     * 淘宝识别规则优先于通用快站规则，两者互斥，不会因淘宝解析失败再尝试快站解析。
     * 默认先把重定向地址记入详情，具体解析器再决定是否用该地址替换正文。
     *
     * @param exchange 回退可能修改正文、淘宝详情和 matched；单纯替换重定向地址不代表转链成功
     */
    private void exchangeRedirectFallback(JdLinkExchange exchange) {
        if (StringUtils.isBlank(exchange.redirectUrl)) {
            return;
        }
        ShortUrlDetail detail = exchange.detail;
        detail.setReplaceUrl(exchange.redirectUrl);
        detail.addExchangeLog("存在重定向链接, 判断是否执行重定向转链：" + exchange.redirectUrl);
        String originalContent = exchange.content;
        boolean replaceRedirect = true;
        if (needAnalysisTbUrl(exchange.redirectUrl)) {
            replaceRedirect = exchangeTbMiddlePage(exchange);
        } else if (exchange.redirectUrl.contains(".kuaizhan.com")) {
            replaceRedirect = exchangeKuaizhanPage(exchange);
        } else {
            detail.addExchangeLog("重定向链接【" + exchange.redirectUrl + "】, 非sup331.kuaizhan.com，不执行重定向转链");
        }
        if (StringUtils.isNotBlank(exchange.failureReason)) {
            // 多表单已处理一部分后才发现无效数据时，也保留当前原链接，之前其他链接的替换不受影响。
            exchange.content = originalContent;
            return;
        }
        if (replaceRedirect) {
            exchange.content = exchange.content.replace(exchange.url, exchange.redirectUrl);
        }
    }

    /**
     * 解析淘宝中间页：优先还原 cyg888.cn/ios.html 复制口令，再查 s.cyg888.cn，否则读取 taowords/word。
     * 参数只有一个值时直接转换，多个值时按顺序转换并拼接对应的 tips。
     * 专用中间页的 HTTP/响应格式失败直接终止；其他 URL 解析和淘宝调用异常沿用原捕获回退规则。
     *
     * @param exchange 包含待解析的重定向地址和待替换正文
     * @return true 表示仍需用重定向地址替换原链接；false 表示已替换成功，或上游异常禁止替换
     */
    private boolean exchangeTbMiddlePage(JdLinkExchange exchange) {
        try {
            // ios 页的 word 是带符号的原始口令，先还原页面复制内容，避免 apiTb 再次错误包装。
            Result<String> iosCommand = CygIosCommandParser.parse(exchange.redirectUrl);
            if (!iosCommand.isSuccess()) {
                exchange.failureReason = "淘宝中间页解析失败：" + iosCommand.getMessage();
                return false;
            }
            if (StringUtils.isNotBlank(iosCommand.getResult())) {
                exchange.detail.addExchangeLog("已按初一哥 ios 页面规则提取完整淘口令");
                return !exchangeSingleTbCommand(exchange, apiTbWithTvCommand(iosCommand.getResult()));
            }
            URL url = new URL(EncodeUtils.decodeUrl(exchange.redirectUrl));
            Map<String, Param> parameters = extractParameterMap(url);
            Result<String> commandResult = getScyg888CnCommand(exchange.redirectUrl, parameters);
            // 没有专用口令属于正常空结果，继续解析 taowords/word 参数。
            if (!commandResult.isSuccess()) {
                exchange.failureReason = "淘宝中间页解析失败：" + commandResult.getMessage();
                return false;
            }
            String command = commandResult.getResult();
            if (StringUtils.isNotBlank(command)) {
                // 专用口令存在时，即使转链失败也不再尝试参数口令。
                return !exchangeSingleTbCommand(exchange, apiTbWithTvCommand(command));
            }
            if (MapUtils.isNotEmpty(parameters)) {
                // 只有 taowords 参数不存在才选 word；taowords 存在但无有效值时也不改选 word。
                Param param = Optional.ofNullable(parameters.get("taowords")).orElse(parameters.get("word"));
                if (param != null && CollectionUtils.isNotEmpty(param.getValues())) {
                    if (param.getValues().size() == 1) {
                        return !exchangeSingleTbCommand(exchange, apiTb(param.getValues().get(0)));
                    }
                    return exchangeMultipleTbCommands(exchange, param, parameters.get("tips"));
                }
            }
        } catch (Exception e) {
            log.error("middlePageContent 解析链接url失败 {}", exchange.redirectUrl, e);
        }
        return true;
    }

    /**
     * 应用单个淘宝口令的转换结果：先记录详情，再替换正文，最后标记当前链接成功。
     * 不额外校验空口令；若替换时抛出异常，由中间页入口捕获，保留已经写入的详情。
     *
     * @param exchange 保存替换后的正文及成功状态
     * @param response 已完成的淘宝接口调用结果
     * @return true 表示口令替换完成；false 表示接口未成功。此返回值与中间页方法的回退标志含义相反
     */
    private boolean exchangeSingleTbCommand(JdLinkExchange exchange, Result<GeneralConvertResp> response) {
        if (!Result.isOK(response)) {
            return false;
        }
        GeneralConvertResp product = response.getResult();
        recordTbProduct(exchange.detail, product);
        exchange.content = exchange.content.replace(exchange.url, product.getTbkPwd());
        exchange.matched = true;
        return true;
    }

    /**
     * 依次转换多个淘宝口令，仅全部接口返回成功才一次性替换正文，避免写入不完整的口令组。
     * 每项按“提示（若有）+ 换行 + 口令 + 换行”拼接，保留最后的换行；详情记录最后一次成功结果。
     * 中途返回非成功结果会清除 matched，但不回滚详情；中途抛异常则由中间页捕获，
     * 保留此前的 matched。因此前一项成功、后一项异常时，仍可能以成功状态执行重定向回退。
     *
     * @param exchange 保存累计详情及匹配状态，全部成功后更新正文
     * @param param 按 URL 参数出现顺序保存的口令列表
     * @param tipParam 可为空，提示通过下标与口令对应，数量不足时省略对应提示
     * @return true 表示仍需替换重定向地址；false 表示整组口令已写入正文
     */
    private boolean exchangeMultipleTbCommands(JdLinkExchange exchange, Param param, Param tipParam) {
        StringBuilder replacement = new StringBuilder();
        List<String> tips = new ArrayList<>();
        if (tipParam != null && CollectionUtils.isNotEmpty(tipParam.getValues())) {
            tips = tipParam.getValues();
        }
        for (int i = 0; i < param.getValues().size(); i++) {
            Result<GeneralConvertResp> response = apiTb(param.getValues().get(i));
            if (!Result.isOK(response)) {
                exchange.matched = false;
                break;
            }
            GeneralConvertResp product = response.getResult();
            recordTbProduct(exchange.detail, product);
            exchange.matched = true;
            if (tips.size() > i) {
                replacement.append(tips.get(i)).append("\n");
            }
            replacement.append(product.getTbkPwd()).append("\n");
        }
        if (exchange.matched) {
            exchange.content = exchange.content.replace(exchange.url, replacement);
            return false;
        }
        return true;
    }

    /**
     * 通过快站地址中的 k 参数请求页面数据，再从表单中转换淘宝口令。
     * HTTP、空响应及 JSON 格式异常直接失败，禁止重定向替换；正常 JSON 业务失败仍沿用原回退规则。
     * 此处只收敛页面获取与解析异常，后续淘宝口令转换异常仍按原规则传播。
     *
     * @param exchange 页面地址、正文及详情；口令转换成功时可置 matched 为 true
     * @return 是否继续替换重定向地址，不代表转换成功；快站口令转换成功后也仍返回 true
     */
    private boolean exchangeKuaizhanPage(JdLinkExchange exchange) {
        Map<String, String> parameters = UrlUtils.getParametersWithSpilt(exchange.redirectUrl);
        String key = parameters.get("k");
        if (StringUtils.isBlank(key)) {
            exchange.detail.addExchangeLog("重定向链接【" + exchange.redirectUrl + "】, 解析获取不到k的参数，不执行转链");
            DingDingService.sendParseDingDingMsg("快站{},解析获取不到k的参数", exchange.redirectUrl);
            return true;
        }
        String apiUrl = "https://api.cmsv5.iyunzk.com/apis/SuperPage/get?cms_request=1&device_type=web&typ=&key=%s&redirect_url=%s";
        apiUrl = String.format(apiUrl, key, EncodeUtils.encodeUrl(exchange.redirectUrl));
        Result<JSONObject> response = parseMiddlePageResponse(FlameHttpService.doGetChecked(apiUrl));
        if (!Result.isOK(response)) {
            exchange.failureReason = "快站页面解析失败：" + response.getMessage();
            return false;
        }
        JSONObject json = response.getResult();
        JSONArray list = null;
        try {
            if (json.getInteger("code") == null || json.getInteger("code") != 200) {
                exchange.detail.addExchangeLog("重定向链接【" + exchange.redirectUrl + "】, 快站接口返回非成功业务状态");
                return true;
            }
            JSONObject data = json.getJSONObject("data");
            if (data != null) {
                list = data.getJSONArray("list");
            }
        } catch (Exception e) {
            exchange.failureReason = "快站页面解析失败：页面数据结构无效";
            return false;
        }
        if (list != null) {
            exchangeKuaizhanForms(exchange, list);
        }
        // 沿用快站分支的回退替换，即使已转成淘宝口令也继续执行。
        return true;
    }

    /**
     * 遍历快站页面的 list → form → field=tkl，将首个口令字段的完整富文本交给淘宝接口。
     * 每个表单命中首个 tkl 后，不论接口成功与否都通知并退出内层循环，继续处理后续表单。
     * 后续成功会覆盖详情，但正文始终按原 URL 替换，原 URL 已不存在时正文不会随详情再次更新。
     * 后续接口失败不会清除之前的 matched，保留现有的多表单处理行为。
     *
     * @param exchange 保存正文、淘宝详情及成功状态
     * @param list 快站响应 data.list 中的表单容器列表
     */
    private void exchangeKuaizhanForms(JdLinkExchange exchange, JSONArray list) {
        for (int i = 0; i < list.size(); i++) {
            Object value = list.get(i);
            if (value == null) {
                continue;
            }
            if (!(value instanceof JSONObject)) {
                exchange.failureReason = "快站页面解析失败：列表项不是有效对象";
                return;
            }
            JSONObject item = (JSONObject) value;
            if (item.get("form") == null) {
                continue;
            }
            if (!(item.get("form") instanceof JSONArray)) {
                exchange.failureReason = "快站页面解析失败：表单不是有效数组";
                return;
            }
            JSONArray form = item.getJSONArray("form");
            for (int j = 0; j < form.size(); j++) {
                Object field = form.get(j);
                if (field == null) {
                    continue;
                }
                if (!(field instanceof JSONObject)) {
                    exchange.failureReason = "快站页面解析失败：表单字段不是有效对象";
                    return;
                }
                JSONObject resource = (JSONObject) field;
                if (!"tkl".equals(resource.getString("field"))) {
                    continue;
                }
                String richText = resource.getString("value");
                // 快站富文本使用空参数，与 apiTb 的参数口令转链保持区别。
                Result<GeneralConvertResp> response = tbApiService.generalConvert(richText, new HashMap<>());
                String tbkPwd = null;
                if (Result.isOK(response)) {
                    GeneralConvertResp product = response.getResult();
                    tbkPwd = product.getTbkPwd();
                    recordTbProduct(exchange.detail, product);
                    exchange.matched = true;
                    exchange.content = exchange.content.replace(exchange.url, product.getTbkPwd());
                }
                DingDingService.sendParseDingDingMsg("redirectUrl {}, \ntklRichText {}, \n转链后 tbProduct:{}", exchange.redirectUrl, richText, tbkPwd);
                break;
            }
        }
    }

    /**
     * 统一记录淘宝接口成功后的详情；每次成功覆盖商品信息，转链日志则按调用顺序追加。
     * apiRes 仅表示接口成功，不保证后续正文替换成功，也不在此设置 matched。
     * 口令为 null 时保留此前的 replaceUrl，但仍标记接口成功并记录商品，不额外纠正历史空值行为。
     *
     * @param detail 上下文持有的原详情对象，修改后调用方可直接读取
     * @param product 成功响应中的淘宝商品，沿用原流程对非空结果的假设
     */
    private void recordTbProduct(ShortUrlDetail detail, GeneralConvertResp product) {
        String tbkPwd = product.getTbkPwd();
        detail.setApiRes(true);
        if (tbkPwd != null) {
            detail.setReplaceUrl(tbkPwd);
            detail.addExchangeLog(tbkPwd);
        }
        detail.setTbProduct(product);
    }

    /**
     * 组装整单转换结果。失败时发送原有通知并保留部分正文，业务失败返回 401，上游异常返回 20012。
     * 20012 传递到公海处理阶段后直接落失败状态，避免被外层的整单递归重试再次请求。
     * 成功时附带京东商品列表；淘宝商品只保存在链接详情中。即使整单成功，仍可能携带京东失败提示。
     *
     * @param content 截至处理结束时的正文，失败时也保留此前成功替换的内容
     * @param match 最后处理链接的匹配状态；遇失败即停止，因此可用于判断整单结果
     * @param products 成功构建的京东商品，不包含优惠券直通和淘宝回退结果
     * @param errorMsg 京东业务失败的 URL 列表或上游终止原因；成功时在末尾追加原有提示文案
     * @param failureCode 失败结果码，区分可沿用原重试的业务失败与必须停止的上游异常
     * @return 携带正文的成功或失败结果
     */
    private Result<CommandDTO> buildJdExchangeResult(String content, boolean match,
                                                    List<CommandDTO.Product> products, StringBuilder errorMsg, int failureCode) {
        if (!match) {
            String msgFormat = "{} \n 转链结果：{}";
            DingDingService.sendParseDingDingMsg(msgFormat, 1, content, errorMsg.toString());
            Result<CommandDTO> error = Result.ERROR(failureCode, errorMsg.toString());
            CommandDTO commandDTO = new CommandDTO();
            commandDTO.setContent(content);
            error.setResult(commandDTO);
            return error;
        }
        CommandDTO commandDTO = new CommandDTO();
        commandDTO.setContent(content);
        commandDTO.setProducts(products);
        Result<CommandDTO> result = Result.OK(commandDTO);
        if (StringUtils.isNotBlank(errorMsg.toString())) {
            errorMsg.append("以上链接未转链，请辨别");
            result.setMessage(errorMsg.toString());
        }
        return result;
    }

    /**
     * 单条链接在各处理阶段之间传递的临时状态，每条链接单独创建，不在请求间共享。
     * detail 引用上下文中的原对象，修改立即可见；content 在处理返回后交给外层继续处理下一链接。
     * matched 控制是否终止整单，jdFailed 控制是否累计警告，两者可以同时为 true。
     */
    private static final class JdLinkExchange {
        // 文案中提取的原始 URL，所有正文替换始终以此为目标。
        private final String url;
        // 上下文共享的详情对象，保存接口结果、替换地址、日志及耗时。
        private final ShortUrlDetail detail;
        // 当前完整文案，包含之前链接已经完成的替换。
        private String content;
        // 最近一次重定向解析结果，可为空；决定京东失败后能否进入回退分支。
        private String redirectUrl;
        // 实际请求京东接口的地址，可在重试时变化；与详情中固定的首次搜索地址区分。
        private String searchUrl;
        // 当前链接是否按原规则处理成功，不等同于 detail.apiRes，也不要求有商品。
        private boolean matched;
        // 是否进入并完成京东失败分支，包含主动跳过京东的淘宝地址，用于保留历史提示。
        private boolean jdFailed;
        // HTTP 或解析异常的终止原因，优先于普通京东失败提示，不携带响应正文。
        private String failureReason;
        // 当前链接构建出的京东商品；淘宝成功或优惠券直通时仍为空。
        private CommandDTO.Product product;

        private JdLinkExchange(String url, ShortUrlDetail detail, String content) {
            this.url = url;
            this.detail = detail;
            this.content = content;
        }
    }

    private Result<GeneralConvertResp> apiTb(String tbk) {
        String tbCommand = "7(" + tbk + ")/ CA1500";

        // 整个内容直接请求维易接口，做替换
        // https://www.veapi.cn/apidoc/taobaolianmeng/283
        Map<String, Object> objectMap = new HashMap<>();
        objectMap.put("detail", 2);
        objectMap.put("deepcoupon", 1);
        objectMap.put("couponId", 1);
        // https://www.veapi.cn/apidoc/taobaolianmeng/283
        return tbApiService.generalConvert(tbCommand, objectMap);
    }

    private Result<GeneralConvertResp> apiTbWithTvCommand(String tbCommand) {

        // 整个内容直接请求维易接口，做替换
        // https://www.veapi.cn/apidoc/taobaolianmeng/283
        Map<String, Object> objectMap = new HashMap<>();
        objectMap.put("detail", 2);
        objectMap.put("deepcoupon", 1);
        objectMap.put("couponId", 1);
        // https://www.veapi.cn/apidoc/taobaolianmeng/283
        return tbApiService.generalConvert(tbCommand, objectMap);
    }

    private static boolean needAnalysisTbUrl(String searchUrl) {
        if (StringUtils.isBlank(searchUrl)) {
            return false;
        }

        return searchUrl.contains("t.q5url.cn/tkl.html") ||
                searchUrl.contains("t.q5url.cn") ||
                searchUrl.contains("i.kunq5.cn") ||
                searchUrl.contains("qianwum.cn") ||
                searchUrl.contains("gianwum.cn") ||
                searchUrl.contains("suz039.kuaizhan.com") ||
                searchUrl.contains("46v.cn") ||
                searchUrl.contains("cyg888.cn");
    }

    public static Map<String, String> extractParameters(URL url) {
        Map<String, String> parameters = new LinkedHashMap<>();
        String query = url.getQuery();

        if (query != null) {
            String[] pairs = query.split("&");
            for (String pair : pairs) {
                int idx = pair.indexOf("=");
                String key = idx > 0 ? pair.substring(0, idx) : pair;
                String value = idx > 0 && pair.length() > idx + 1 ? pair.substring(idx + 1) : null;
                parameters.put(key, value);
            }
        }

        return parameters;
    }

    public static Map<String, Param> extractParameterMap(URL url) {
        Map<String, Param> parameterMap = new LinkedHashMap<>();
//        String query = url.getQuery();
        String string = url.toString();
        int i = string.indexOf('?');
        if (i <= 0) {
            return new HashMap<>();
        }
        String query = string.substring( i + 1);

        if (query != null) {
            String[] pairs = query.split("&");
            for (String pair : pairs) {
                int idx = pair.indexOf("=");
                String key = idx > 0 ? pair.substring(0, idx) : pair;
                String value = idx > 0 && pair.length() > idx + 1 ? pair.substring(idx + 1) : null;
                Param param = parameterMap.get(key);
                if (param == null) {
                    param = new Param();
                    param.setKey(key);
                }

                param.addValue(value);

                parameterMap.put(key, param);
            }
        }

        return parameterMap;
    }

    @Data
    public static class Param implements Serializable {

        @Serial
        private static final long serialVersionUID = 3207166375858223999L;

        private String key;

        private List<String> values;

        public void addValue(String value) {
            if (CollectionUtils.isEmpty(values)) {
                values = new ArrayList<>();
            }
            values.add(value);
        }
    }


    /**
     * @param content
     * @return
     */
    private static String matchUrl(String content) {
        if (StringUtils.isBlank(content)) {
            return null;
        }
        String[] split = content.split(" ");
        for (String item : split) {
            Matcher matcher = jd.matcher(item);
            if (matcher.find()) {
                String match = matcher.group();
                int i = StringUtils.indexOf(match, "http");
                if (i == 0) {
                    return match;
                }

                return match.substring(i);
            }
        }

        return null;
    }

    /**
     * 获取可用于转链的真实地址，按需抓取中间页、调用解密接口并跟随正常 HTTP 跳转。
     * 解密接口 HTTP 502 时用已抓取页面本地解密一次；其他错误直接失败，不重试请求或执行网页脚本。
     *
     * @param url 原始地址或正常业务重试时的搜索地址
     * @param retryDomains 正常业务重试允许重新解析的域名；不命中时返回 null，沿用原搜索地址
     * @return 成功时携带重定向地址（无需重定向时可为 null）；失败携带阶段与简短原因
     */
    private Result<String> getRedirectUrl(String url, List<String> retryDomains) {
        if (StringUtils.isBlank(url)) {
            return null;
        }
        if (CollectionUtils.isNotEmpty(retryDomains)) {
            boolean match = false;
            for (String retryDomain : retryDomains) {
                if (url.contains(retryDomain)) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                return null;
            }
        }

        long startTime = System.currentTimeMillis();
        String originalUrl = url;
        if (!isValidHttpUrl(url)) {
            return redirectFailure(originalUrl, "地址校验", "不是有效的 HTTP/HTTPS 地址", startTime);
        }
        List<String> logInfos = new ArrayList<>();
        String redirectUrl = null;
        if (needRedirect(url, retryDomains)) {
            logInfos.add("命中重定向规则：" + url);
            if (needDecodeUrl(url)) {
                logInfos.add("命中url解密规则：" + url);
                Result<String> page = OkHttpService.getForLinkResolution(url, true);
                if (!Result.isOK(page)) {
                    return redirectFailure(originalUrl, "抓取中间页", page.getMessage(), startTime);
                }
                String html = page.getResult();
                // 正常中间页需要 HTML；只拦截标题/主标题明确表示 HTTP 错误的页面。
                if (isHttpErrorPage(html)) {
                    return redirectFailure(originalUrl, "抓取中间页", "返回 HTML 错误页", startTime);
                }
                if (html.contains("请在微信客户端打开链接")) {
                    return redirectFailure(originalUrl, "抓取中间页", "请在微信客户端打开链接", startTime);
                }

                Map<String, String> data = new HashMap<>();
                data.put("url", html);
                Result<String> decoded = FlameHttpService.doPostChecked(
                        "https://cat.zhizher.com/cat_url_decrypt", JsonUtils.toJSONString(data));
                if (FlameHttpService.hasHttpStatus(decoded, 502)) {
                    // 只对解密接口的真实 502 做一次纯本地兜底，复用 HTML，不再次请求上游。
                    Result<String> local = LocalLinkDecryptor.decrypt(html);
                    if (!Result.isOK(local)) {
                        return redirectFailure(originalUrl, "解密服务",
                                decoded.getMessage() + "；本地兜底：" + local.getMessage(), startTime);
                    }
                    decoded = local;
                    logInfos.add("解密接口 HTTP 502，使用本地 DES 解密兜底");
                    log.info("解密接口 HTTP 502，本地解密兜底成功");
                }
                if (!Result.isOK(decoded)) {
                    return redirectFailure(originalUrl, "解密服务", decoded.getMessage(), startTime);
                }
                String candidate = decoded.getResult().trim();
                // 解密接口应返回链接；即使 HTTP 为 200，也不能接受任何 HTML 或从 HTML 中提取链接。
                if (candidate.startsWith("<")) {
                    return redirectFailure(originalUrl, "解密服务", "返回 HTML 内容，未获得有效链接", startTime);
                }
                if (candidate.startsWith("weixin://")) {
                    try {
                        candidate = processWeixinUrl(candidate);
                    } catch (Exception e) {
                        return redirectFailure(originalUrl, "微信链接解析", "链接格式无效", startTime);
                    }
                }
                if (!isValidHttpUrl(candidate)) {
                    // 包括空值、0、普通文本、未能解析的微信链接；不记录原始响应以免传播错误页面。
                    return redirectFailure(originalUrl, "解密服务", "未返回有效的 HTTP/HTTPS 链接", startTime);
                }
                url = candidate;
                redirectUrl = candidate;
                // 仅记录已经通过校验的链接，不再保存整份解密入参 HTML。
                logInfos.add("解密结果为：" + candidate);
            }

            Result<String> redirected = OkHttpService.getForLinkResolution(url, false);
            if (!Result.isOK(redirected)) {
                return redirectFailure(originalUrl, "跟随重定向", redirected.getMessage(), startTime);
            }
            String realUrl = redirected.getResult();
            if (!isValidHttpUrl(realUrl)) {
                return redirectFailure(originalUrl, "跟随重定向", "未返回有效的 HTTP/HTTPS 链接", startTime);
            }
            if (!realUrl.equals(url)) {
                redirectUrl = realUrl;
            }
        }
        Result<String> result = Result.OK(redirectUrl);
        if (CollectionUtils.isNotEmpty(logInfos)) {
            result.setMessage(JsonUtils.toJSONString(logInfos));
        }
        return result;
    }

    /** 严格校验整个地址，而非只判断文本中是否包含链接；拒绝 HTML、空白及非法协议/主机。 */
    private boolean isValidHttpUrl(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        try {
            URI uri = new URI(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && StringUtils.isNotBlank(uri.getHost()) && HttpUrl.parse(value) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 识别状态码被网关改成 200 的标准错误页；仅检查标题，避免把正常页面正文中的错误示例误判。 */
    private boolean isHttpErrorPage(String html) {
        org.jsoup.nodes.Document document = Jsoup.parse(html);
        String errorHeading = "(?i)^(?:HTTP\\s+)?(?:404\\s+not\\s+found|410\\s+gone|"
                + "500\\s+internal\\s+server\\s+error|502\\s+bad\\s+gateway|"
                + "503\\s+(?:service\\s+unavailable|service\\s+temporarily\\s+unavailable|temporarily\\s+unavailable)|"
                + "504\\s+gateway\\s+(?:timeout|time-out))\\b.*";
        return document.title().trim().matches(errorHeading)
                || document.select("h1").text().trim().matches(errorHeading);
    }

    /** 记录原地址、失败阶段及耗时；实际 HTTP 状态来自请求层，HTML 中的数字不作为状态码。 */
    private Result<String> redirectFailure(String originalUrl, String stage, String reason, long startTime) {
        String message = "链接解析失败：" + stage + "：" + reason;
        log.warn("链接解析失败 url:{}, stage:{}, reason:{}, elapsedMs:{}",
                originalUrl, stage, reason, System.currentTimeMillis() - startTime);
        return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, message);
    }

    private String processWeixinUrl(String url) {
        // weixin://dl/business/?appid=wx91d27dbf599dff74&path=pages/union/proxy/proxy&query=spreadUrl=https%3A%2F%2Fu.jd.com%2FqaLkcfv
        if (StringUtils.isBlank(url) || !url.startsWith("weixin://")) {
            return url;
        }

        Map<String, String> parameters = UrlUtils.getWeixinParameters(url);
        String query = parameters.get("query");
        if (StringUtils.isBlank(query)) {
            return url;
        }

        Matcher matcher = jd.matcher(query);
        if (matcher.find()) {
            return matcher.group();
        }

        return url;
    }


    private boolean needRedirect(String uri, List<String> retryUrls) {
        if (StringUtils.isBlank(uri)) {
            return false;
        }
        // 不需要重定向的域名
        List<String> list = new ArrayList<>();
        list.add("item.jd.com");
        list.add("u.jd.com");
        list.add("coupon.m.jd.com");
        list.add("3.cn");
        list.add("pro.m.jd.com");
        list.add("prodev.m.jd.com");
        list.add("coupon.jd.com");
        String host = null;
        try {
            URL url = new URL(uri);
            host = url.getHost();
            // 重试后的白名单
            if (CollectionUtils.isNotEmpty(retryUrls) && retryUrls.contains(host)) {
                return true;
            }

            return !list.contains(host);
        } catch (Exception e) {
            log.error("needRedirect 异常， uri:{}", uri, e);
        }

        return false;
    }

    private boolean needDecodeUrl(String uri) {
        if (StringUtils.isBlank(uri)) {
            return false;
        }
        // 不需要重定向的域名
        List<String> list = new ArrayList<>();
        list.add("t.q5url.cn");
        list.add("y.q5url.cn");
//        list.add("jd.q5url.cn");
        list.add("cyg888.cn");
        list.add("i.kun7.cn");
        list.add("kurl04.cn");
        list.add("m.cute-cat.cn");
        list.add("4kma.cn");
        list.add("i.kunq5.cn");
        list.add("qianwum.cn");
        list.add("gianwum.cn");


        list.add("y-03.cn");

        String host = null;
        try {
            URL url = new URL(uri);
            host = url.getHost();

            return list.contains(host);
        } catch (Exception e) {
            log.error("needRedirect 异常， uri:{}", uri, e);
        }

        return false;
    }

    private CommandDTO.Product buildJdProduct(JdUnionIdPromotion promotion) {
        if (promotion == null || StringUtils.isBlank(promotion.getSkuName())) {
            return null;
        }
        CommandDTO.Product product = new CommandDTO.Product();

        product.setItemUrl(promotion.getShortURL());
        product.setCommand(null);
        // todo coupon
        CommandDTO.Item item = new CommandDTO.Item();

        item.setTitle(promotion.getSkuName());

        long reservePrice = 0L;
        long originalPrice = 0L;
        if (promotion.getPriceInfo() != null) {
            originalPrice = BigDecimal.valueOf(promotion.getPriceInfo().getPrice()).multiply(new BigDecimal(100)).longValue();
            reservePrice = BigDecimal.valueOf(promotion.getPriceInfo().getLowestPrice()).multiply(new BigDecimal(100)).longValue();
        }
        item.setReservePrice(reservePrice);
        item.setOriginalPrice(originalPrice);

        long commissionRate = 0L;
        long commission = 0L;
        if (promotion.getCommissionInfo() != null) {
            commissionRate = BigDecimal.valueOf(promotion.getCommissionInfo().getCommissionShare()).multiply(new BigDecimal(100)).longValue();
            commission = BigDecimal.valueOf(promotion.getCommissionInfo().getCommission()).multiply(new BigDecimal(100)).longValue();
        }
        item.setCommissionRate(commissionRate);
        item.setCommission(commission);

        if (promotion.getImageInfo() != null && CollectionUtils.isNotEmpty(promotion.getImageInfo().getImageList())) {
            item.setImage(promotion.getImageInfo().getImageList().get(0).getUrl());
        }

        if (promotion.getShopInfo() != null) {
            item.setShopTitle(promotion.getShopInfo().getShopName());
        }
        item.setId(null);
        product.setItem(item);

        return product;
    }


    /**
     * 获取专用淘宝中间页口令；不适用或正常响应中没有口令时返回成功空值，继续参数口令解析。
     * HTTP、空响应或 JSON 格式异常返回失败，调用方必须终止，不能继续用重定向地址替换正文。
     */
    private Result<String> getScyg888CnCommand(String url, Map<String, Param> parameterMap) {
        if (!url.contains("s.cyg888.cn") || MapUtils.isEmpty(parameterMap) || parameterMap.get("sn") == null || CollectionUtils.isEmpty(parameterMap.get("sn").getValues())) {
            return Result.OK(null);
        }
        String sn = parameterMap.get("sn").getValues().get(0);
        String target = "http://s.cyg888.cn/api_v3/middle.php?sn=%s&type=get_page_detail&password=";
        target = String.format(target, sn);
        Map<String, String> headerMap = new HashMap<>();
        headerMap.put("Referer", url);

        Result<JSONObject> response = parseMiddlePageResponse(OkHttpService.getForLinkResolution(target, true, headerMap));
        if (!Result.isOK(response)) {
            return Result.ERROR(response.getCode(), response.getMessage());
        }
        JSONObject object = response.getResult();
        if (!(object.get("data") instanceof JSONArray)) {
            return Result.OK(null);
        }
        JSONArray array = object.getJSONArray("data");
        if (array.isEmpty()) {
            return Result.OK(null);
        }
        // 不用 getJSONObject 隐式解析字符串元素，避免 data 中的错误页面进入异常堆栈或被当作空口令回退。
        if (!(array.get(0) instanceof JSONObject)) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "页面数据结构无效");
        }
        String content = ((JSONObject) array.get(0)).getString("content");
        if (StringUtils.isBlank(content)) {
            return Result.OK(null);
        }
        if (isHttpErrorPage(content)) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "页面内容为 HTML 错误页");
        }
        return Result.OK(StringUtils.replace(content, "<br>", ""));
    }

    /** 中间页数据接口应返回 JSON；HTML/普通文本/空响应只生成简短失败原因，不写入日志或正文。 */
    private Result<JSONObject> parseMiddlePageResponse(Result<String> response) {
        if (!Result.isOK(response)) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, response.getMessage());
        }
        String body = response.getResult().trim();
        if (body.startsWith("<")) {
            return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "返回 HTML 内容，未获得页面数据");
        }
        try {
            JSONObject object = JSONObject.parseObject(body);
            if (object != null) {
                return Result.OK(object);
            }
        } catch (Exception e) {
            // JSON 解析异常可能包含完整响应，故不输出异常堆栈或消息。
        }
        return Result.ERROR(FlameHttpService.UPSTREAM_FAILURE_CODE, "未返回有效的 JSON 页面数据");
    }

//    public static void main(String[] args) throws Exception {
//        String content = "weixin://dl/business/?appid=wx91d27dbf599dff74&path=pages/union/proxy/proxy&query=spreadUrl=https%3A%2F%2Fu.jd.com%2FqaLkcfv";
//        Map<String, String> parameters = UrlUtils.getWeixinParameters(content);
//
//        String url = "http://s.cyg888.cn/v3/middle/pattern1.php?sn=mTAtrk&apikey=BS75X0GF0RH&Q93v=axpgtSh1yaflueYx";
//        URL urlObj = new URL(EncodeUtils.decodeUrl(url));
//        Map<String, Param> parameterMap = extractParameterMap(urlObj);
//
//
//
//        System.out.println(reponse);
//    }
}

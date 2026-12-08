package com.bazaarready.seo;

import com.bazaarready.profile.ProfileDtos.ProductResponse;
import com.bazaarready.profile.ProfileDtos.ProfileResponse;
import com.bazaarready.site.ImageService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Map;

/**
 * After a shop page's controller has filled the model, adds what the page head needs for search engines and
 * link previews: the preview photo and the schema.org data (see SeoSupport). Done here, in Java, because
 * templates may not call beans.
 */
@Configuration
class SeoInterceptor implements WebMvcConfigurer, HandlerInterceptor {

    private final SeoSupport seo;

    SeoInterceptor(SeoSupport seo) {
        this.seo = seo;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/s/**");
    }

    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler, ModelAndView mav) {
        if (mav == null || !(mav.getModel().get("shop") instanceof ProfileResponse shop)) {
            return;
        }
        Map<String, Object> model = mav.getModel();
        String image = null;
        if (model.get("item") instanceof ProductResponse item) {
            if (model.get("pictures") instanceof Map<?, ?> pictures && pictures.get(item.id()) instanceof ImageService.Picture pic) {
                image = pic.url();
            }
            model.put("ldJson", seo.productData(shop, item, image));
        } else if (model.get("hero") instanceof ImageService.Picture hero) {
            image = hero.url();
            model.put("ldJson", seo.shopData(shop, image));
        }
        model.put("ogImage", seo.image(image));
    }
}

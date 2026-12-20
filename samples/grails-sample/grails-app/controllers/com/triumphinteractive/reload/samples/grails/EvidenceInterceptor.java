package com.triumphinteractive.reload.samples.grails;

import grails.artefact.Interceptor;
import grails.databinding.CollectionDataBindingSource;
import grails.interceptors.Matcher;
import grails.web.UrlConverter;
import grails.web.mapping.LinkGenerator;
import grails.web.mapping.mvc.RedirectEventListener;
import grails.web.mime.MimeUtility;
import grails.web.mvc.FlashScope;
import grails.web.pages.GrailsLayoutSelector;
import grails.web.pages.GrailsRenderViewMutator;
import grails.web.render.NamedJsonRenderer;
import grails.web.servlet.mvc.GrailsParameterMap;
import groovy.lang.Closure;
import groovy.lang.Writable;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.grails.web.servlet.mvc.ActionResultTransformer;
import org.grails.web.servlet.mvc.GrailsWebRequest;
import org.grails.web.util.GrailsApplicationAttributes;
import org.springframework.context.ApplicationContext;
import org.springframework.validation.BindingResult;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.support.RequestDataValueProcessor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Java interceptor fixture used to characterize Grails artefact registration and structural reloads. */
public final class EvidenceInterceptor implements Interceptor {
    public static final String REQUEST_ATTRIBUTE = EvidenceInterceptor.class.getName() + ".evidence";
    private int order;

    @Override
    public boolean doesMatch() {
        return doesMatch(requestAttributes().getRequest());
    }

    @Override
    public boolean doesMatch(final HttpServletRequest request) {
        return request.getRequestURI().equals(request.getContextPath() + "/interceptor");
    }

    @Override
    public boolean before() {
        final ServletRequestAttributes attributes = requestAttributes();
        attributes.getRequest().setAttribute(REQUEST_ATTRIBUTE, evidence());
        return true;
    }

    public String evidence() {
        return "interceptor-v1";
    }

    @Override
    public boolean after() {
        return true;
    }

    @Override
    public void afterView() {
    }

    @Override
    public Matcher matchAll() {
        throw unsupported();
    }

    @Override
    public Matcher match(final Map arguments) {
        throw unsupported();
    }

    @Override
    public Collection<Matcher> getMatchers() {
        return List.of();
    }

    @Override
    public Map<String, Object> getModel() {
        return Map.of();
    }

    @Override
    public void setModel(final Map<String, Object> model) {
    }

    @Override
    public String getView() {
        return null;
    }

    @Override
    public void setView(final String view) {
    }

    @Override
    public ModelAndView getModelAndView() {
        return null;
    }

    @Override
    public void setModelAndView(final ModelAndView modelAndView) {
    }

    @Override
    public Throwable getThrowable() {
        return null;
    }

    @Override
    public void header(final String name, final Object value) {
        requestAttributes().getResponse().setHeader(name, String.valueOf(value));
    }

    @Override
    public void render(final Map arguments) {
        throw unsupported();
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public void setOrder(final int value) {
        order = value;
    }

    @Override
    public BindingResult bindData(final Object target, final Object source, final Map arguments) {
        throw unsupported();
    }

    @Override
    public BindingResult bindData(final Object target, final Object source) {
        throw unsupported();
    }

    @Override
    public BindingResult bindData(final Object target, final Object source, final String includeExclude) {
        throw unsupported();
    }

    @Override
    public BindingResult bindData(final Object target, final Object source, final List includeExclude) {
        throw unsupported();
    }

    @Override
    public BindingResult bindData(
        final Object target,
        final Object source,
        final List includeExclude,
        final String includeExcludeType
    ) {
        throw unsupported();
    }

    @Override
    public BindingResult bindData(
        final Object target,
        final Object source,
        final Map arguments,
        final String includeExclude
    ) {
        throw unsupported();
    }

    @Override
    public void bindData(final Class targetType, final Collection targets, final CollectionDataBindingSource source) {
        throw unsupported();
    }

    @Override
    public GrailsWebRequest currentRequestAttributes() {
        return (GrailsWebRequest) RequestContextHolder.currentRequestAttributes();
    }

    @Override
    public GrailsApplicationAttributes getGrailsAttributes() {
        return null;
    }

    @Override
    public String getControllerName() {
        return null;
    }

    @Override
    public String getControllerNamespace() {
        return null;
    }

    @Override
    public grails.core.GrailsControllerClass getControllerClass() {
        return null;
    }

    @Override
    public String getPluginContextPath() {
        return null;
    }

    @Override
    public String getActionName() {
        return null;
    }

    @Override
    public FlashScope getFlash() {
        return null;
    }

    @Override
    public GrailsParameterMap getParams() {
        return null;
    }

    @Override
    public GrailsWebRequest getWebRequest() {
        return currentRequestAttributes();
    }

    @Override
    public grails.core.GrailsApplication getGrailsApplication() {
        return null;
    }

    @Override
    public HttpServletRequest getRequest() {
        return requestAttributes().getRequest();
    }

    @Override
    public HttpSession getSession() {
        return getRequest().getSession();
    }

    @Override
    public ApplicationContext getApplicationContext() {
        return null;
    }

    @Override
    public HttpServletResponse getResponse() {
        return requestAttributes().getResponse();
    }

    @Override
    public ServletContext getServletContext() {
        return getRequest().getServletContext();
    }

    @Override
    public void setRedirectListeners(final Collection<RedirectEventListener> listeners) {
    }

    @Override
    public void setRequestDataValueProcessor(final RequestDataValueProcessor processor) {
    }

    @Override
    public void setGrailsLinkGenerator(final LinkGenerator linkGenerator) {
    }

    @Override
    public LinkGenerator getGrailsLinkGenerator() {
        return null;
    }

    @Override
    public void redirect(final Object arguments) {
        throw unsupported();
    }

    @Override
    public void redirect(final Map arguments) {
        throw unsupported();
    }

    @Override
    public Map getChainModel() {
        return Map.of();
    }

    @Override
    public void chain(final Map arguments) {
        throw unsupported();
    }

    @Override
    public boolean isUseJsessionId() {
        return false;
    }

    @Override
    public void setUseJsessionId(final boolean useJsessionId) {
    }

    @Override
    public void setUrlConverter(final UrlConverter urlConverter) {
    }

    @Override
    public String forward(final Map arguments) {
        throw unsupported();
    }

    @Override
    public void setNamedJsonRenderer(final NamedJsonRenderer renderer) {
    }

    @Override
    public NamedJsonRenderer getNamedJsonRenderer() {
        return null;
    }

    @Override
    public void setGrailsRenderViewMutator(final GrailsRenderViewMutator mutator) {
    }

    @Override
    public void setGrailsLayoutSelector(final GrailsLayoutSelector selector) {
    }

    @Override
    public void setMimeUtility(final MimeUtility mimeUtility) {
    }

    @Override
    public void setActionResultTransformers(final ActionResultTransformer... transformers) {
    }

    @Override
    public void render(final Object value) {
        throw unsupported();
    }

    @Override
    public void render(final Closure closure) {
        throw unsupported();
    }

    @Override
    public void render(final Map arguments, final Closure closure) {
        throw unsupported();
    }

    @Override
    public void render(final Map arguments, final CharSequence value) {
        throw unsupported();
    }

    @Override
    public void render(final CharSequence value) {
        throw unsupported();
    }

    @Override
    public void render(final Map arguments, final Writable writable) {
        throw unsupported();
    }

    private static ServletRequestAttributes requestAttributes() {
        return (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
    }

    private static UnsupportedOperationException unsupported() {
        return new UnsupportedOperationException("Unused by EvidenceInterceptor");
    }
}

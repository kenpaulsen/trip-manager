package com.sun.jsft.event;

import jakarta.faces.event.AbortProcessingException;
import jakarta.faces.event.AjaxBehaviorEvent;
import org.primefaces.behavior.ajax.AjaxBehaviorListenerImpl;

/**
 *  <p> This class is used to handle an p:ajax event.</p>
 *
 *  @author Ken Paulsen (kenapaulsen@gmail.com)
 */
public class PFAjaxBehaviorEventListener extends AjaxBehaviorListenerImpl {
    private final AjaxBehaviorEventListener delegate;

// FIXME: I think this class may need to implement stateholder.... see superclass and ensure "type" is persisted across serialization!!
    /**
     *  <p> This constructor requires the f:ajax event type so that it can be
     *      used later to distinguish between different Ajax events.</p>
     */
    public PFAjaxBehaviorEventListener(String type) {
        super();
        delegate = new AjaxBehaviorEventListener(type);
    }

    /**
     *  <p> This method processes the <code>AjaxBehaviorEvent</code>.</p>
     *
     *  @param event the <code>AjaxBehaviorEvent</code> instance that is being processed.
     *
     *  @throws AbortProcessingException if lifecycle processing should cease for this request.
     */
    public void processAjaxBehavior(AjaxBehaviorEvent event) throws AbortProcessingException {
        delegate.processAjaxBehavior(event);
    }

    /**
     *  <p> Two listeners for the same ajax event type are the same listener, as two
     *      <code>AjaxBehaviorEventListener</code>s are. <code>EventHandler</code> adds one per
     *      <code>&lt;jsft:event type="ajax"&gt;</code> tag and relies on "remove, then re-add" to keep a
     *      single one on the behavior. Without this, a component with two such tags kept two, each firing the
     *      <code>AjaxEvent</code> that runs BOTH tags' commands, so every command ran twice per request.</p>
     */
    @Override
    public boolean equals(Object obj) {
        return obj == this || (obj != null && obj.getClass().equals(getClass())
                && delegate.equals(((PFAjaxBehaviorEventListener) obj).delegate));
    }

    @Override
    public int hashCode() {
        return delegate.hashCode();
    }
}

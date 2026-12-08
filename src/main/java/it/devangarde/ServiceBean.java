package it.devangarde;

import com.ibm.commons.util.io.json.JsonGenerator;
import com.ibm.commons.util.io.json.JsonJavaFactory;
import com.ibm.commons.util.io.json.JsonJavaObject;
import com.ibm.commons.util.io.json.JsonParser;

import java.util.Map;
import java.util.HashMap;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import java.net.URLDecoder;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.ibm.domino.services.ResponseCode;
import com.ibm.domino.services.ServiceException;
import com.ibm.domino.services.rest.RestServiceEngine;
import com.ibm.xsp.extlib.component.rest.CustomService;
import com.ibm.xsp.extlib.util.ExtLibUtil;

import lotus.domino.*;

public class ServiceBean extends com.ibm.xsp.extlib.component.rest.CustomServiceBean {
	
	private RestServiceEngine engine;
	protected HttpServletRequest request;
	protected HttpServletResponse response;
	protected JsonJavaObject payload;
	protected JsonJavaObject body;
	protected Map<String, String> queryString;

   	protected Session session;
	protected Database db;
    
	public void renderService(CustomService service, RestServiceEngine engine) throws ServiceException {
		this.engine = engine;
		this.request = engine.getHttpRequest();
		this.response = engine.getHttpResponse();
		
		this.response.setHeader("Content-Type", "application/json; charset=UTF-8");
		
		this.body = new JsonJavaObject();

		// fail() rather than throw: a ServiceException thrown from here is
		// wrapped by CustomService as "Error while rendering service"
		if (!isAnonymousNoAccess()) {
			this.fail(new IllegalStateException("invalidAnonymousAclAccess"), ResponseCode.INTERNAL_ERROR);
			return;
		}

		this.buildQueryString();
		this.buildPayload();
		
		try {
			this.session = ExtLibUtil.getCurrentSessionAsSigner();
			this.db = this.session.getCurrentDatabase();

            Method m = this.getClass().getDeclaredMethod(this.request.getMethod().toLowerCase());
            m.invoke(this);
		} catch (NoSuchMethodException e) {
			String method = this.request.getMethod();
			if (method.compareToIgnoreCase("head") == 0) return;
			throw new ServiceException(new Exception("unsupportedMethod"), ResponseCode.BAD_REQUEST);
		} catch (InvocationTargetException e) {
            // unwrap and rethrow the real exception thrown inside get()/post()/etc.
            Throwable cause = e.getCause();
            /*System.out.println(e);
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new RuntimeException(cause);
            */
            if (cause instanceof BadRequestException) {
            	this.fail(cause, ResponseCode.BAD_REQUEST);
            } else if (cause instanceof UnauthorizedException) {
            	this.fail(cause, ResponseCode.UNAUTHORIZED);
            } else {
            	this.fail(cause, ResponseCode.INTERNAL_ERROR);
            }
		} catch (Exception e) {
			e.printStackTrace();
			throw new ServiceException(e, e instanceof BadRequestException ? ResponseCode.BAD_REQUEST : ResponseCode.INTERNAL_ERROR);
		} finally {
			this.close();
		}
		
	}
	
	/**
	 * The application is only safe when Anonymous has No Access (plus the
	 * "Read public documents" attribute): with any higher level anonymous
	 * users could read the profiles directly. Without an explicit Anonymous
	 * entry, Domino gives anonymous users the -Default- level.
	 * Read as signer, since an anonymous user cannot read the ACL; the
	 * database is not recycled here, it is the same handle used later.
	 */
	private static boolean isAnonymousNoAccess() throws ServiceException {
		ACL acl = null;
		try {
			acl = ExtLibUtil.getCurrentSessionAsSigner().getCurrentDatabase().getACL();
			ACLEntry entry = acl.getEntry("Anonymous");
			if (entry == null) entry = acl.getEntry("-Default-");
			return entry == null || entry.getLevel() == ACL.LEVEL_NOACCESS;
		} catch (NotesException e) {
			throw new ServiceException(e, ResponseCode.INTERNAL_ERROR);
		} finally {
			try { if (acl != null) acl.recycle(); } catch (NotesException ignored) {}
		}
	}

	/** Secret used to derive the captcha token key: the replica ID of this database. */
	protected String getSalt() throws NotesException {
		return this.db.getReplicaID();
	}

	protected boolean isMethod(String method) {
		return (0 == this.request.getMethod().compareToIgnoreCase(method));
	}
	
    protected void fail(Throwable t, ResponseCode rc) {
    	// only log 500 errors to the server console
        if (rc.httpStatusCode >= 500 && rc.httpStatusCode < 600) t.printStackTrace();
        ServiceException ex = new ServiceException((Exception) t, rc);
        this.engine.displayError(ex);
    }
	
    protected void close() {
        try {
            try {
                PrintWriter writer = this.response.getWriter();
                JsonGenerator.toJson(JsonJavaFactory.instanceEx, writer, this.body, true);
                writer.close();
            } catch (IllegalStateException isex) {
                // getWriter not available when engine.displayError() was already called
            }

            this.db.recycle();
			this.session.recycle();

        } catch (Exception e) {
            e.printStackTrace();
            this.response.setStatus(500);
        }
    }
	
	protected String formatTimestamp(Object dateTime) throws Exception {
		if (dateTime == null) return null;
		if (dateTime instanceof DateTime) return ((DateTime)dateTime).toJavaDate().toInstant().toString();
		if (dateTime instanceof java.util.Date) return ((java.util.Date)dateTime).toInstant().toString();
		throw new Exception("unsupportedDateTime");
	}
	
	private void buildQueryString() {
		this.queryString = new HashMap<>();
		String raw = this.request.getQueryString();
		if (raw == null || raw.isEmpty()) return;
        String[] pairs = raw.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf("=");
            String key;
            String value = "";
            
            // If '=' is present, split key and value, otherwise treat as key without value
            try {
	            if (idx > -1) {
	                key = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
	                value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
	            } else {
	                key = URLDecoder.decode(pair, "UTF-8");
	            }
	            this.queryString.put(key, value);
            } catch (UnsupportedEncodingException ex) {
            	// TODO
            }
        }
	}
	
	private void buildPayload() {
		try (BufferedReader reader = this.request.getReader()) {
			// instanceEx: nested objects come back as JsonJavaObject (the plain
			// factory would build bare HashMaps instead)
			Object parsed = JsonParser.fromJson(JsonJavaFactory.instanceEx, reader);
			this.payload = (parsed instanceof JsonJavaObject) ? (JsonJavaObject) parsed : null;
		} catch (Exception e) {
			//e.printStackTrace();
		}
	}
	
}

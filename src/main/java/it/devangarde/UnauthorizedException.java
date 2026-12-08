package it.devangarde;

/** Thrown by the APIs reserved to authenticated users: answered with a 401. */
public class UnauthorizedException extends Exception {

	private static final long serialVersionUID = 1L;

	public UnauthorizedException() {
		super("authenticationRequired");
	}

	public UnauthorizedException(String message) {
		super(message);
	}
}

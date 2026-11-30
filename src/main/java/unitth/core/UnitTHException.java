/*
 * MIT License - see LICENSE.txt
 */

package unitth.core;

/**
 * This is the exception class for JUnitTH specific exceptions.
 * 
 */
public class UnitTHException extends Exception {

	static final long serialVersionUID = 3L;

	private final String msg;

	/**
	 * Ctor for the UnitTH exception, takes a message as in parameter.
	 * 
	 * @param msg
	 *            An message for this exception; only the first one is used.
	 */
	public UnitTHException(String... msg) {
		this.msg = msg.length > 0 && msg[0] != null ? msg[0] : "undef";
	}
	
	@Override
	public String getMessage() {
		return msg;
	}
}

/* eof */

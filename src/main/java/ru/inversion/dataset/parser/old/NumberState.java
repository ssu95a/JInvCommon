package ru.inversion.dataset.parser.old;

import ru.inversion.dataset.parser.SqlNumericLiteral;

import java.math.BigDecimal;

/**
 *
 * @author ssu @
 */
public class NumberState extends AbstractState {

	private boolean		  eof		 = false;
	private boolean		  isDecimal	 = false;
	private StringBuilder numberText = null;
	
	public NumberState() {
	
	}
	
	@Override
	protected void clear() {
		isDecimal = false;
		numberText= null;
	}
	/** */
	@Override
	protected boolean doProcess( ReaderScaner.IContext context) {
		
		if( context.current() == '.' ) {

			if ( isDecimal )
				throw new NumberFormatException("SQLParser: error digit format");
			
			isDecimal = true;

			numberText.append( context.current() );
			
			return true;
		}
		else {

			if( isDigit( context.current() ) || ( numberText == null && context.current() == '-' ) )
			{	
				if( numberText == null )
					numberText = new StringBuilder();
		
				numberText.append( context.current() );
				
				return true;
			}
		}
		
		if( isAlpha( context.current() ) )
			throw new NumberFormatException("SQLParser: error digit format");
		
		return false;
	}
	/** */
	@Override
	protected SQLItem produceItem() {

		if( isDecimal )
			return new SQLItem( new BigDecimal( numberText.toString() ), SQLItem.ItemTypeEnum.DECIMAL );

		String text = numberText.toString();
		Number value = SqlNumericLiteral.parse(text);
		return value == null
				? new SQLItem( text, SQLItem.ItemTypeEnum.TEXT_EXPRESSION )
				: new SQLItem( value, SQLItem.ItemTypeEnum.INTEGER );
	}
}

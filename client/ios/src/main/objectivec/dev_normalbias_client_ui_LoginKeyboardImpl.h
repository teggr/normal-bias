#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

@interface dev_normalbias_client_ui_LoginKeyboardImpl : NSObject
-(void)configure:(BOOL)active param1:(BOOL)previous param2:(BOOL)next;
-(BOOL)isSupported;
-(int)takeCommand;
@end

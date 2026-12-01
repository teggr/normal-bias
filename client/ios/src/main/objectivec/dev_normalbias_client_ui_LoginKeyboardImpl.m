#import "dev_normalbias_client_ui_LoginKeyboardImpl.h"
#import "dev_normalbias_client_ui_LoginKeyboardEvents.h"
#import "CodenameOne_GLViewController.h"
#import "CN1UITextField.h"

// UIKit work is main-thread-only. Java owns the active form, field order and gating.
static BOOL nbLoginActive = NO, nbPrevious = NO, nbNext = NO;
@interface NBLoginKeyboardTarget : NSObject {
    UITextField *_field;
    UIView *_originalAccessory;
    UIToolbar *_toolbar;
    UIBarButtonItem *_previous, *_next;
}
-(void)update;
-(void)detach;
-(void)previous:(id)sender;
-(void)next:(id)sender;
-(void)done:(id)sender;
@end
static NBLoginKeyboardTarget *nbTarget;

@implementation NBLoginKeyboardTarget
-(id)init {
    if ((self = [super init])) {
        [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(begin:) name:UITextFieldTextDidBeginEditingNotification object:nil];
        [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(end:) name:UITextFieldTextDidEndEditingNotification object:nil];
    }
    return self;
}
-(void)begin:(NSNotification*)note {
    if (!nbLoginActive || ![note.object isKindOfClass:[CN1UITextField class]]) return;
    [self detach];
    _field = [note.object retain];
    _originalAccessory = [_field.inputAccessoryView retain];
    _toolbar = [[UIToolbar alloc] init];
    [_toolbar sizeToFit];
    _previous = [[UIBarButtonItem alloc] initWithImage:[UIImage systemImageNamed:@"chevron.up"] style:UIBarButtonItemStylePlain target:self action:@selector(previous:)];
    _previous.accessibilityLabel = @"Previous field";
    _next = [[UIBarButtonItem alloc] initWithImage:[UIImage systemImageNamed:@"chevron.down"] style:UIBarButtonItemStylePlain target:self action:@selector(next:)];
    _next.accessibilityLabel = @"Next field";
    UIBarButtonItem *space = [[[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemFlexibleSpace target:nil action:nil] autorelease];
    UIBarButtonItem *done = [[[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemDone target:self action:@selector(done:)] autorelease];
    _toolbar.items = @[_previous, _next, space, done];
    [self update];
    _field.inputAccessoryView = _toolbar;
    [_field reloadInputViews];
}
-(void)end:(NSNotification*)note { if (note.object == _field) [self detach]; }
-(void)update { _previous.enabled = nbPrevious; _next.enabled = nbNext; }
-(void)detach {
    if (_field != nil && _field.inputAccessoryView == _toolbar) {
        _field.inputAccessoryView = _originalAccessory;
        if (_field.isFirstResponder) [_field reloadInputViews];
    }
    [_field release]; _field = nil;
    [_originalAccessory release]; _originalAccessory = nil;
    [_toolbar release]; _toolbar = nil;
    [_previous release]; _previous = nil;
    [_next release]; _next = nil;
}
-(void)previous:(id)sender { if (nbLoginActive && nbPrevious) dev_normalbias_client_ui_LoginKeyboardEvents_move___int(CN1_THREAD_GET_STATE_PASS_ARG -1); }
-(void)next:(id)sender { if (nbLoginActive && nbNext) dev_normalbias_client_ui_LoginKeyboardEvents_move___int(CN1_THREAD_GET_STATE_PASS_ARG 2); }
-(void)done:(id)sender { if (nbLoginActive) dev_normalbias_client_ui_LoginKeyboardEvents_move___int(CN1_THREAD_GET_STATE_PASS_ARG 0); }
@end

// CN1UITextField has no keyCommands override in 7.0.282. Outside LoginForm this
// category returns the inherited commands unchanged; it never swizzles UIKit.
@implementation CN1UITextField (NormalBiasLoginNavigation)
-(NSArray<UIKeyCommand*>*)keyCommands {
    NSArray *inherited = [super keyCommands] ?: @[];
    if (!nbLoginActive) return inherited;
    UIKeyCommand *next = [UIKeyCommand keyCommandWithInput:@"\t" modifierFlags:0 action:@selector(nbLoginTab:)];
    UIKeyCommand *previous = [UIKeyCommand keyCommandWithInput:@"\t" modifierFlags:UIKeyModifierShift action:@selector(nbLoginTab:)];
    if (@available(iOS 15.0, *)) {
        next.wantsPriorityOverSystemBehavior = YES;
        previous.wantsPriorityOverSystemBehavior = YES;
    }
    return [inherited arrayByAddingObjectsFromArray:@[next, previous]];
}
-(void)nbLoginTab:(UIKeyCommand*)command {
    if (!nbLoginActive || !self.isFirstResponder) return;
    dev_normalbias_client_ui_LoginKeyboardEvents_move___int(CN1_THREAD_GET_STATE_PASS_ARG (command.modifierFlags & UIKeyModifierShift) ? -1 : 1);
}
@end

@implementation dev_normalbias_client_ui_LoginKeyboardImpl
-(void)configure:(BOOL)active param1:(BOOL)previous param2:(BOOL)next {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (nbTarget == nil) nbTarget = [[NBLoginKeyboardTarget alloc] init];
        nbLoginActive = active; nbPrevious = previous; nbNext = next;
        if (!active) [nbTarget detach]; else [nbTarget update];
    });
}
-(BOOL)isSupported { return YES; }
-(int)takeCommand { return 0; }
@end
